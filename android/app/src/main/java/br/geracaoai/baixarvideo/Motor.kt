package br.geracaoai.baixarvideo

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.webkit.WebSettings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Motor de download: várias conexões no mesmo arquivo (como o 1DM), direto para a Galeria (Filmes/Baixar Vídeo).
 *  - link direto de vídeo: até 16 conexões, pedaços de 4 MB, cada pedaço gravado na posição certa do arquivo;
 *  - lista HLS (.m3u8): 16 pedaços ao mesmo tempo, AES-128 quando houver, e vira MP4 sem recodificar;
 *  - página de site: pergunta ao servidor yt-dlp qual é o vídeo (ou baixa por ele quando o site exige).
 */
object Motor {
    enum class Estado { FILA, PREPARANDO, BAIXANDO, JUNTANDO, PRONTO, ERRO, CANCELADO }
    data class Item(
        val id: Long, val titulo: String, val origem: String, val estado: Estado = Estado.FILA,
        val baixado: Long = 0, val total: Long = -1, val velocidade: Long = 0, val conexoes: Int = 0,
        val msg: String = "", val destino: String? = null,
    ) { val prog get() = if (total > 0) (baixado.toFloat() / total).coerceIn(0f, 1f) else 0f }

    data class Pedido(val url: String, val titulo: String?, val headers: Map<String, String>)

    val itens = MutableStateFlow<List<Item>>(emptyList())
    const val SERVIDOR = "https://baixar-video-ezck.onrender.com"
    private const val CONEXOES = 16
    private const val PEDACO = 4L shl 20
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val vagas = Semaphore(3)
    private val jobs = ConcurrentHashMap<Long, Job>()
    private val pedidos = ConcurrentHashMap<Long, Pedido>()
    private var nextId = System.currentTimeMillis()
    @Volatile private var ua = "Mozilla/5.0 (Linux; Android)"

    /** Várias conexões TCP de verdade (HTTP/1.1), como o 1DM; HTTP/2 juntaria tudo numa conexão só. */
    val http: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(64, 5, TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply { maxRequests = 256; maxRequestsPerHost = 64 })
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true).followSslRedirects(true).retryOnConnectionFailure(true)
        .build()
    private val lento: OkHttpClient = http.newBuilder().readTimeout(300, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS).build()

    fun init(c: Context) {
        app = c.applicationContext
        // a identidade normal do navegador do próprio celular
        ua = runCatching { WebSettings.getDefaultUserAgent(app) }.getOrDefault(ua)
    }

    private fun set(id: Long, f: (Item) -> Item) = itens.update { l -> l.map { if (it.id == id) f(it) else it } }

    fun baixar(c: Context, url: String, titulo: String? = null, headers: Map<String, String> = emptyMap()) {
        init(c)
        if (url.trim().startsWith("magnet:", true)) { Torrent.adicionar(app, url.trim()); return }
        // Post do X/Twitter: acha o vídeo pelo endpoint público de incorporação (sem login) e baixa cada um
        if (Twitter.ehPost(url) && headers.isEmpty()) {
            scope.launch {
                val vs = runCatching { Twitter.videos(url) }.getOrDefault(emptyList())
                if (vs.isEmpty()) withContext(Dispatchers.Main) { baixarDireto(url, titulo, headers) }
                else withContext(Dispatchers.Main) { vs.forEach { v -> baixarDireto(v.url, titulo ?: v.titulo, mapOf("Referer" to "https://x.com/")) } }
            }
            return
        }
        baixarDireto(url, titulo, headers)
    }

    private fun baixarDireto(url: String, titulo: String?, headers: Map<String, String>) {
        val u = url.trim().let { if (it.startsWith("http", true)) it else "https://$it" }
        val id = nextId++
        pedidos[id] = Pedido(u, titulo, headers)
        itens.update { listOf(Item(id, titulo?.takeIf { it.isNotBlank() } ?: nomeDoLink(u), u)) + it }
        BaixarService.iniciar(app)
        jobs[id] = scope.launch { vagas.withPermit { rodar(id) } }
    }

    /** Item da lista criado por outro motor (torrent). */
    fun novoItem(titulo: String, origem: String): Long {
        val id = nextId++
        pedidos[id] = Pedido(origem, null, emptyMap())
        itens.update { listOf(Item(id, titulo, origem)) + it }
        return id
    }
    fun atualizar(id: Long, f: (Item) -> Item) = set(id, f)
    val aoCancelar = ConcurrentHashMap<Long, () -> Unit>()

    fun cancelar(id: Long) { aoCancelar.remove(id)?.invoke(); jobs[id]?.cancel(); set(id) { if (it.estado == Estado.PRONTO) it else it.copy(estado = Estado.CANCELADO, velocidade = 0, msg = "Cancelado") } }
    fun tentarDeNovo(id: Long) {
        val p = pedidos[id] ?: return
        itens.update { l -> l.filter { it.id != id } }
        baixar(app, p.url, p.titulo, p.headers)
    }
    fun limpar() = itens.update { l -> l.filter { it.estado !in setOf(Estado.PRONTO, Estado.ERRO, Estado.CANCELADO) } }
    fun ativos() = itens.value.count { it.estado in setOf(Estado.FILA, Estado.PREPARANDO, Estado.BAIXANDO, Estado.JUNTANDO) }

    // ------------------------------------------------------------------------------------------------
    private enum class Tipo { DIRETO, HLS, FLUXO }
    private class Alvo(val tipo: Tipo, val url: String, val headers: Map<String, String>, val titulo: String? = null, val resposta: Response? = null)

    private suspend fun rodar(id: Long) {
        val p = pedidos[id] ?: return
        try {
            set(id) { it.copy(estado = Estado.PREPARANDO, msg = "Descobrindo o vídeo…") }
            val a = resolver(p)
            a.titulo?.takeIf { it.isNotBlank() && p.titulo.isNullOrBlank() }?.let { t -> set(id) { it.copy(titulo = t) } }
            when (a.tipo) {
                Tipo.DIRETO -> direto(id, a)
                Tipo.HLS -> hls(id, a)
                Tipo.FLUXO -> fluxo(id, a)
            }
        } catch (e: CancellationException) {
            set(id) { it.copy(estado = Estado.CANCELADO, velocidade = 0, msg = "Cancelado") }
        } catch (e: Throwable) {
            set(id) { it.copy(estado = Estado.ERRO, velocidade = 0, msg = e.message?.take(200) ?: e.javaClass.simpleName) }
        } finally { jobs.remove(id) }
    }

    private fun req(url: String, h: Map<String, String>, range: String? = null) = Request.Builder().url(url).apply {
        header("User-Agent", h["User-Agent"] ?: ua)
        h.forEach { (k, v) -> if (!k.equals("User-Agent", true) && !k.equals("Range", true) && !k.equals("Accept-Encoding", true)) header(k, v) }
        header("Accept-Encoding", "identity")
        if (range != null) header("Range", range)
    }.build()

    private class Sonda(val code: Int, val tipo: String, val total: Long, val ranges: Boolean, val urlFinal: String)

    private fun sondar(url: String, h: Map<String, String>): Sonda =
        http.newCall(req(url, h, "bytes=0-0")).execute().use { r ->
            val ct = r.header("Content-Type").orEmpty().lowercase()
            val cr = r.header("Content-Range")
            val total = cr?.substringAfter('/')?.toLongOrNull() ?: r.header("Content-Length")?.toLongOrNull()?.takeIf { r.code == 200 } ?: -1
            Sonda(r.code, ct, total, r.code == 206 && total > 0, r.request.url.toString())
        }

    private fun ehHls(u: String) = u.lowercase().substringBefore('?').endsWith(".m3u8") || u.contains("m3u8", true) && !pareceArquivo(u)
    private fun pareceArquivo(u: String) = Regex("""\.(mp4|m4v|mkv|webm|mov|avi|flv|3gp|ts|wmv)(\?|#|$)""", RegexOption.IGNORE_CASE).containsMatchIn(u)

    private suspend fun resolver(p: Pedido): Alvo = withContext(Dispatchers.IO) {
        if (ehHls(p.url)) return@withContext Alvo(Tipo.HLS, p.url, p.headers)
        val s = runCatching { sondar(p.url, p.headers) }.getOrNull()
        if (s != null && s.code in 200..299) {
            if (s.tipo.contains("mpegurl")) return@withContext Alvo(Tipo.HLS, s.urlFinal, p.headers)
            if (s.tipo.startsWith("video/") || s.tipo.startsWith("audio/") || (pareceArquivo(p.url) && !s.tipo.contains("html")) ||
                (s.tipo.contains("octet-stream") && s.total > 512 * 1024))
                return@withContext Alvo(Tipo.DIRETO, p.url, p.headers)
        } else if (pareceArquivo(p.url) && p.headers.isNotEmpty()) return@withContext Alvo(Tipo.DIRETO, p.url, p.headers)
        servidor(p.url)
    }

    /** Página de site: o servidor yt-dlp diz qual é o vídeo (ou baixa por ele quando o site exige). */
    private fun servidor(url: String): Alvo {
        val body = JSONObject().put("url", url).toString().toRequestBody("application/json".toMediaType())
        val r = lento.newCall(Request.Builder().url("$SERVIDOR/api/download").post(body).build()).execute()
        val ct = r.header("Content-Type").orEmpty()
        if (!ct.contains("json")) {
            if (!r.isSuccessful) { r.close(); throw IOException("Servidor respondeu ${r.code}") }
            val nome = r.header("Content-Disposition")?.let { Regex("""filename\*?=(?:UTF-8'')?"?([^";]+)""").find(it)?.groupValues?.get(1) }
            return Alvo(Tipo.FLUXO, url, emptyMap(), nome?.substringBeforeLast('.'), r)
        }
        val j = r.use { JSONObject(it.body?.string() ?: "{}") }
        if (!j.optBoolean("ok")) throw IOException(j.optString("error").ifBlank { "Não achei vídeo nesse link." })
        val titulo = j.optString("title").ifBlank { null }
        return when (j.optString("method")) {
            "redirect" -> {
                val d = j.getString("url")
                if (ehHls(d)) Alvo(Tipo.HLS, d, emptyMap(), titulo) else Alvo(Tipo.DIRETO, d, emptyMap(), titulo)
            }
            "proxy" -> {
                val pb = JSONObject().put("page_url", j.optString("page_url", url)).put("url", url).toString().toRequestBody("application/json".toMediaType())
                val pr = lento.newCall(Request.Builder().url("$SERVIDOR/api/proxy").post(pb).build()).execute()
                if (!pr.isSuccessful) { pr.close(); throw IOException("Servidor (proxy) respondeu ${pr.code}") }
                Alvo(Tipo.FLUXO, url, emptyMap(), titulo, pr)
            }
            else -> throw IOException("Resposta inesperada do servidor.")
        }
    }

    // ------------------------------------------------------------------ Galeria
    internal fun criarNaGaleria(nome: String, mime: String): Uri {
        val v = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, nome)
            put(MediaStore.Video.Media.MIME_TYPE, mime)
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Baixar Vídeo")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return app.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v)
            ?: throw IOException("Não consegui criar o arquivo na Galeria.")
    }
    internal fun liberar(uri: Uri) { app.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null) }
    internal fun apagar(uri: Uri) { runCatching { app.contentResolver.delete(uri, null, null) } }

    internal fun nomeArquivo(titulo: String, ext: String): String {
        val t = titulo.replace(Regex("""[\\/:*?"<>|\n\r\t]"""), " ").replace(Regex("\\s+"), " ").trim().take(90).ifBlank { "video" }
        return "$t.$ext"
    }
    private fun extDe(url: String, ct: String) = when {
        ct.contains("webm") -> "webm"; ct.contains("matroska") -> "mkv"; ct.contains("quicktime") -> "mov"; ct.contains("mp2t") -> "ts"
        else -> Regex("""\.(mp4|m4v|mkv|webm|mov|avi|flv|3gp|ts|wmv)(\?|#|$)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.lowercase() ?: "mp4"
    }
    internal fun mimeDe(ext: String) = when (ext) { "webm" -> "video/webm"; "mkv" -> "video/x-matroska"; "mov" -> "video/quicktime"; "ts" -> "video/mp2t"; "avi" -> "video/x-msvideo"; "3gp" -> "video/3gpp"; else -> "video/mp4" }
    fun nomeDoLink(u: String) = runCatching { Uri.parse(u).lastPathSegment?.substringBeforeLast('.')?.takeIf { it.length > 2 } ?: Uri.parse(u).host }.getOrNull() ?: "vídeo"

    /** Mede a velocidade (média dos últimos ~2 s) e mostra na lista. */
    private fun CoroutineScope.medidor(id: Long, baixado: AtomicLong, total: Long, conexoes: () -> Int) = launch {
        val janela = ArrayDeque<Pair<Long, Long>>()
        while (isActive) {
            delay(400)
            val agora = System.currentTimeMillis(); val b = baixado.get()
            janela.addLast(agora to b); while (janela.size > 6) janela.removeFirst()
            val (t0, b0) = janela.first()
            val vel = if (agora > t0) (b - b0) * 1000 / (agora - t0) else 0
            set(id) { it.copy(estado = Estado.BAIXANDO, baixado = b, total = total, velocidade = vel, conexoes = conexoes(), msg = "") }
        }
    }

    // ------------------------------------------------------------------ link direto (várias conexões)
    private suspend fun direto(id: Long, a: Alvo) = withContext(Dispatchers.IO) {
        val s = sondar(a.url, a.headers)
        if (s.code !in 200..299) throw IOException("O site respondeu ${s.code} (link expirado ou protegido).")
        val ext = extDe(s.urlFinal, s.tipo)
        val titulo = itens.value.firstOrNull { it.id == id }?.titulo ?: "video"
        val uri = criarNaGaleria(nomeArquivo(titulo, ext), mimeDe(ext))
        try {
            app.contentResolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                val ch = FileOutputStream(pfd.fileDescriptor).channel
                if (s.ranges && s.total > 2 * PEDACO) paralelo(id, a, s.total, ch) else sequencial(id, http.newCall(req(a.url, a.headers)).execute(), ch)
            }
            liberar(uri)
            set(id) { it.copy(estado = Estado.PRONTO, velocidade = 0, conexoes = 0, msg = "Salvo na Galeria (Filmes/Baixar Vídeo)", destino = uri.toString()) }
        } catch (e: Throwable) { apagar(uri); throw e }
    }

    private suspend fun paralelo(id: Long, a: Alvo, total: Long, ch: FileChannel) = coroutineScope {
        val n = (total + PEDACO - 1) / PEDACO
        val prox = AtomicLong(0); val baixado = AtomicLong(0); val ativas = java.util.concurrent.atomic.AtomicInteger(0)
        val med = medidor(id, baixado, total) { ativas.get() }
        val workers = (1..minOf(CONEXOES.toLong(), n).toInt()).map {
            launch(Dispatchers.IO) {
                ativas.incrementAndGet()
                try {
                    while (true) {
                        val k = prox.getAndIncrement(); if (k >= n) break
                        val ini = k * PEDACO; val fim = minOf(total, ini + PEDACO) - 1
                        var pos = ini; var tent = 0
                        while (pos <= fim) {
                            ensureActive()
                            try {
                                http.newCall(req(a.url, a.headers, "bytes=$pos-$fim")).execute().use { r ->
                                    if (r.code != 206) throw IOException("O site parou de aceitar pedaços (${r.code}).")
                                    val src = r.body!!.byteStream(); val buf = ByteArray(256 * 1024)
                                    while (pos <= fim) {
                                        ensureActive()
                                        val q = src.read(buf, 0, minOf(buf.size.toLong(), fim - pos + 1).toInt()); if (q < 0) break
                                        val bb = ByteBuffer.wrap(buf, 0, q); var w = pos
                                        while (bb.hasRemaining()) w += ch.write(bb, w)
                                        pos += q; baixado.addAndGet(q.toLong())
                                    }
                                }
                                tent = 0
                            } catch (e: IOException) { if (++tent > 8) throw e; delay(400L * tent) }
                        }
                    }
                } finally { ativas.decrementAndGet() }
            }
        }
        workers.joinAll(); med.cancel()
    }

    private suspend fun sequencial(id: Long, r: Response, ch: FileChannel) = coroutineScope {
        r.use {
            if (!r.isSuccessful) throw IOException("O site respondeu ${r.code}.")
            val total = r.body!!.contentLength(); val baixado = AtomicLong(0)
            val med = medidor(id, baixado, total) { 1 }
            val src = r.body!!.byteStream(); val buf = ByteArray(512 * 1024); var pos = 0L
            try {
                while (true) {
                    ensureActive()
                    val q = src.read(buf); if (q < 0) break
                    val bb = ByteBuffer.wrap(buf, 0, q); while (bb.hasRemaining()) pos += ch.write(bb, pos)
                    baixado.addAndGet(q.toLong())
                }
            } finally { med.cancel() }
        }
    }

    /** Arquivo que o servidor entrega (site que exige o servidor). */
    private suspend fun fluxo(id: Long, a: Alvo) = withContext(Dispatchers.IO) {
        val r = a.resposta ?: throw IOException("Sem resposta do servidor.")
        val titulo = itens.value.firstOrNull { it.id == id }?.titulo ?: "video"
        val ext = extDe(r.request.url.toString(), r.header("Content-Type").orEmpty()).let { if (it == "ts") "mp4" else it }
        val uri = criarNaGaleria(nomeArquivo(titulo, ext), mimeDe(ext))
        try {
            app.contentResolver.openFileDescriptor(uri, "rw")!!.use { pfd -> sequencial(id, r, FileOutputStream(pfd.fileDescriptor).channel) }
            liberar(uri)
            set(id) { it.copy(estado = Estado.PRONTO, velocidade = 0, conexoes = 0, msg = "Salvo na Galeria (Filmes/Baixar Vídeo)", destino = uri.toString()) }
        } catch (e: Throwable) { apagar(uri); throw e }
    }

    // ------------------------------------------------------------------ HLS (.m3u8)
    private class Seg(val url: String, val chave: String?, val iv: ByteArray?, val seq: Long)

    private fun texto(url: String, h: Map<String, String>): Pair<String, String> =
        http.newCall(req(url, h)).execute().use { r -> if (!r.isSuccessful) throw IOException("Lista HLS: ${r.code}"); (r.body?.string() ?: "") to r.request.url.toString() }

    private fun abs(base: String, u: String) = base.toHttpUrlOrNull()?.resolve(u)?.toString() ?: u

    private suspend fun hls(id: Long, a: Alvo) = withContext(Dispatchers.IO) {
        var (txt, base) = texto(a.url, a.headers)
        // lista principal: escolhe a melhor qualidade
        if (txt.contains("#EXT-X-STREAM-INF")) {
            val linhas = txt.lines()
            var melhor: String? = null; var melhorBw = -1L
            for (i in linhas.indices) if (linhas[i].startsWith("#EXT-X-STREAM-INF")) {
                val res = Regex("""RESOLUTION=(\d+)x(\d+)""").find(linhas[i])?.let { it.groupValues[1].toLong() * it.groupValues[2].toLong() } ?: 0L
                val bw = Regex("""BANDWIDTH=(\d+)""").find(linhas[i])?.groupValues?.get(1)?.toLong() ?: 0L
                val nota = res * 1000 + bw / 1000
                val u = linhas.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: continue
                if (nota > melhorBw) { melhorBw = nota; melhor = abs(base, u.trim()) }
            }
            val esc = melhor ?: throw IOException("Lista HLS sem vídeo.")
            texto(esc, a.headers).let { txt = it.first; base = it.second }
        }
        if (txt.contains("METHOD=SAMPLE-AES", true) || txt.contains("com.widevine", true) || txt.contains("com.apple.streamingkeydelivery", true))
            throw IOException("Esse vídeo tem proteção (DRM): não dá para baixar.")
        val segs = ArrayList<Seg>(); var chave: String? = null; var iv: ByteArray? = null; var seq = Regex("""#EXT-X-MEDIA-SEQUENCE:(\d+)""").find(txt)?.groupValues?.get(1)?.toLong() ?: 0L
        var init: String? = null
        for (l in txt.lines().map { it.trim() }) {
            when {
                l.startsWith("#EXT-X-KEY") -> {
                    chave = if (l.contains("METHOD=NONE")) null else Regex("""URI="([^"]+)"""").find(l)?.groupValues?.get(1)?.let { abs(base, it) }
                    iv = Regex("""IV=0[xX]([0-9a-fA-F]+)""").find(l)?.groupValues?.get(1)?.padStart(32, '0')?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()
                }
                l.startsWith("#EXT-X-MAP") -> init = Regex("""URI="([^"]+)"""").find(l)?.groupValues?.get(1)?.let { abs(base, it) }
                l.isNotBlank() && !l.startsWith("#") -> { segs += Seg(abs(base, l), chave, iv, seq); seq++ }
            }
        }
        if (segs.isEmpty()) throw IOException("Lista HLS vazia (ao vivo?).")
        val pasta = File(app.cacheDir, "hls_$id").apply { deleteRecursively(); mkdirs() }
        val chaves = ConcurrentHashMap<String, ByteArray>()
        try {
            val baixado = AtomicLong(0); val feitos = AtomicLong(0); val prox = AtomicLong(0)
            coroutineScope {
                val med = launch {
                    val janela = ArrayDeque<Pair<Long, Long>>()
                    while (isActive) {
                        delay(400)
                        val agora = System.currentTimeMillis(); val b = baixado.get()
                        janela.addLast(agora to b); while (janela.size > 6) janela.removeFirst()
                        val (t0, b0) = janela.first(); val vel = if (agora > t0) (b - b0) * 1000 / (agora - t0) else 0
                        val f = feitos.get()
                        // total estimado pelos pedaços já baixados
                        val est = if (f > 0) b * segs.size / f else -1
                        set(id) { it.copy(estado = Estado.BAIXANDO, baixado = b, total = est, velocidade = vel, conexoes = minOf(CONEXOES, segs.size), msg = "pedaço $f de ${segs.size}") }
                    }
                }
                (1..minOf(CONEXOES, segs.size)).map {
                    launch(Dispatchers.IO) {
                        while (true) {
                            val k = prox.getAndIncrement().toInt(); if (k >= segs.size) break
                            val s = segs[k]; var tent = 0
                            while (true) {
                                ensureActive()
                                try {
                                    var dados = http.newCall(req(s.url, a.headers)).execute().use { r ->
                                        if (!r.isSuccessful) throw IOException("pedaço ${k + 1}: ${r.code}")
                                        r.body!!.bytes()
                                    }
                                    if (s.chave != null) {
                                        val kb = chaves.getOrPut(s.chave) { http.newCall(req(s.chave, a.headers)).execute().use { it.body!!.bytes() } }
                                        val ivb = s.iv ?: ByteArray(16).also { b -> var v = s.seq; for (j in 15 downTo 8) { b[j] = (v and 0xff).toByte(); v = v shr 8 } }
                                        dados = Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(kb, "AES"), IvParameterSpec(ivb)) }.doFinal(dados)
                                    }
                                    File(pasta, "%06d".format(k)).writeBytes(dados)
                                    baixado.addAndGet(dados.size.toLong()); feitos.incrementAndGet()
                                    break
                                } catch (e: IOException) { if (++tent > 6) throw e; delay(500L * tent) }
                            }
                        }
                    }
                }.joinAll()
                med.cancel()
            }
            set(id) { it.copy(estado = Estado.JUNTANDO, velocidade = 0, msg = "Juntando os pedaços em MP4 (sem perder qualidade)…") }
            val fmp4 = init != null
            val junto = File(pasta, if (fmp4) "junto.mp4" else "junto.ts")
            junto.outputStream().buffered(1 shl 20).use { o ->
                if (init != null) o.write(http.newCall(req(init!!, a.headers)).execute().use { it.body!!.bytes() })
                for (k in segs.indices) { val f = File(pasta, "%06d".format(k)); f.inputStream().use { it.copyTo(o, 1 shl 20) }; f.delete() }
            }
            // vira MP4 de verdade (sem recodificar) para a Galeria tocar e mostrar a duração
            val mp4 = File(pasta, "final.mp4"); val tmp = File(pasta, "remux.mp4")
            val pronto = runCatching { Remux.toMp4(listOf(junto), tmp); if (!Faststart.process(tmp, mp4)) tmp.renameTo(mp4); mp4 }.getOrNull()?.takeIf { it.length() > 1024 }
            val arquivo = pronto ?: junto
            val ext = if (pronto != null || fmp4) "mp4" else "ts"
            val titulo = itens.value.firstOrNull { it.id == id }?.titulo ?: "video"
            val uri = criarNaGaleria(nomeArquivo(titulo, ext), mimeDe(ext))
            try {
                app.contentResolver.openOutputStream(uri)!!.use { o -> arquivo.inputStream().use { it.copyTo(o, 1 shl 20) } }
                liberar(uri)
            } catch (e: Throwable) { apagar(uri); throw e }
            set(id) { it.copy(estado = Estado.PRONTO, baixado = arquivo.length(), total = arquivo.length(), conexoes = 0, msg = "Salvo na Galeria (Filmes/Baixar Vídeo)", destino = uri.toString()) }
        } finally { pasta.deleteRecursively() }
    }

    fun fmt(b: Long): String = when { b >= 1L shl 30 -> "%.2f GB".format(b / 1073741824.0); b >= 1L shl 20 -> "%.1f MB".format(b / 1048576.0); b >= 0 -> "%.0f KB".format(b / 1024.0); else -> "?" }
}
