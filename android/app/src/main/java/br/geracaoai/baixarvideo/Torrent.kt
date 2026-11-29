package br.geracaoai.baixarvideo

import android.content.Context
import kotlinx.coroutines.*
import org.libtorrent4j.*
import org.libtorrent4j.alerts.*
import org.libtorrent4j.swig.remove_flags_t
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_flags_t
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Magnet (torrent) → Galeria. Baixa só os vídeos do torrent (sem freios: download/envio sem limite, até 1000
 * conexões, DHT, rastreadores públicos extras), depois move cada vídeo para Filmes/Baixar Vídeo e apaga o temporário.
 * Toda chamada à biblioteca nativa roda numa única thread.
 */
object Torrent {
    private lateinit var app: Context
    private val nativo = Executors.newSingleThreadExecutor { Thread(it, "torrent-nativo") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sessao: SessionManager? = null
    private val hashes = ConcurrentHashMap<Long, String>()
    private val escolhidos = ConcurrentHashMap<Long, List<Int>>()
    private val metadados = ConcurrentHashMap.newKeySet<Long>()
    private var poll: Job? = null

    private val TRACKERS = listOf(
        "udp://tracker.opentrackr.org:1337/announce", "udp://open.demonii.com:1337/announce", "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce", "udp://exodus.desync.com:6969/announce", "udp://tracker.moeking.me:6969/announce",
        "udp://explodie.org:6969/announce", "udp://tracker.dler.org:6969/announce", "udp://tracker.tiny-vps.com:6969/announce",
        "udp://opentracker.io:6969/announce", "udp://tracker.theoks.net:6969/announce", "udp://tracker1.bt.moack.co.kr:80/announce",
        "udp://tracker.bittor.pw:1337/announce", "udp://p4p.arenabg.com:1337/announce", "https://tracker.tamersunion.org:443/announce",
        "http://tracker.openbittorrent.com:80/announce", "udp://9.rarbg.com:2810/announce", "udp://tracker.internetwarriors.net:1337/announce",
    )

    private fun pasta() = File(app.getExternalFilesDir(null) ?: app.filesDir, "torrents").apply { mkdirs() }
    private fun nomeDe(m: String) = Regex("""[?&]dn=([^&]+)""").find(m)?.groupValues?.get(1)?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) } ?: "Torrent"
    private fun ehVideo(p: String) = p.substringAfterLast('.').lowercase() in setOf("mp4", "mkv", "mov", "avi", "webm", "m4v", "ts", "wmv", "flv", "3gp")

    fun adicionar(c: Context, magnet: String) {
        app = c.applicationContext
        val id = Motor.novoItem(nomeDe(magnet), magnet)
        Motor.atualizar(id) { it.copy(estado = Motor.Estado.PREPARANDO, msg = "Lendo o magnet…") }
        Motor.aoCancelar[id] = { remover(id); metadados.remove(id) }
        BaixarService.iniciar(app)
        val hex = Regex("""btih:([0-9a-fA-F]{40})""").find(magnet)?.groupValues?.get(1)?.lowercase()
        if (hex == null) { Motor.atualizar(id) { it.copy(estado = Motor.Estado.ERRO, msg = "Magnet sem código (btih) válido.") }; return }
        hashes[id] = hex; metadados += id
        nativo.execute {
            try {
                val s = garantirSessao()
                val m = magnet + TRACKERS.filter { !magnet.contains(java.net.URLEncoder.encode(it, "UTF-8")) }.joinToString("") { "&tr=" + java.net.URLEncoder.encode(it, "UTF-8") }
                s.download(m, pasta(), torrent_flags_t())
            } catch (e: Throwable) { Motor.atualizar(id) { it.copy(estado = Motor.Estado.ERRO, msg = "Não consegui abrir o magnet: ${e.message}") } }
        }
        iniciarPoll()
    }

    private fun garantirSessao(): SessionManager {
        sessao?.let { return it }
        System.loadLibrary("torrent4j")
        val s = SessionManager()
        s.addListener(object : AlertListener {
            override fun types(): IntArray? = null
            override fun alert(alert: Alert<*>) { if (alert.type() == AlertType.METADATA_RECEIVED) nativo.execute { escolher() } }
        })
        // gravação simples (sem mmap: não derruba o app se o disco enche)
        s.start(SessionParams().also { it.setPosixDiskIO() })
        runCatching {
            val p = s.settings()
            fun i(k: settings_pack.int_types, v: Int) { runCatching { p.setInteger(k.swigValue(), v) } }
            fun b(k: settings_pack.bool_types, v: Boolean) { runCatching { p.setBoolean(k.swigValue(), v) } }
            i(settings_pack.int_types.download_rate_limit, 0)
            i(settings_pack.int_types.upload_rate_limit, 0)
            i(settings_pack.int_types.connections_limit, 1000)
            i(settings_pack.int_types.connection_speed, 500)
            i(settings_pack.int_types.torrent_connect_boost, 100)
            i(settings_pack.int_types.peer_connect_timeout, 7)
            i(settings_pack.int_types.active_downloads, 8)
            i(settings_pack.int_types.active_limit, 16)
            i(settings_pack.int_types.unchoke_slots_limit, 40)
            i(settings_pack.int_types.max_out_request_queue, 1500)
            i(settings_pack.int_types.max_allowed_in_request_queue, 2000)
            i(settings_pack.int_types.aio_threads, 16)
            i(settings_pack.int_types.hashing_threads, 4)
            i(settings_pack.int_types.max_queued_disk_bytes, 128 * 1024 * 1024)
            i(settings_pack.int_types.send_buffer_watermark, 8 * 1024 * 1024)
            i(settings_pack.int_types.send_buffer_low_watermark, 1024 * 1024)
            i(settings_pack.int_types.send_buffer_watermark_factor, 150)
            i(settings_pack.int_types.recv_socket_buffer_size, 4 * 1024 * 1024)
            i(settings_pack.int_types.send_socket_buffer_size, 4 * 1024 * 1024)
            b(settings_pack.bool_types.enable_dht, true)
            b(settings_pack.bool_types.enable_lsd, true)
            b(settings_pack.bool_types.announce_to_all_trackers, true)
            b(settings_pack.bool_types.announce_to_all_tiers, true)
            s.applySettings(p)
        }
        sessao = s
        return s
    }

    private fun handle(id: Long): TorrentHandle? = runCatching { sessao?.find(Sha1Hash.parseHex(hashes[id] ?: return null))?.takeIf { it.isValid() } }.getOrNull()

    /** Metadados chegaram: baixa os vídeos (se não houver vídeo, todos os arquivos). */
    private fun escolher() {
        for (id in metadados.toList()) {
            val h = handle(id) ?: continue
            val fs = h.torrentFile()?.files() ?: continue
            metadados.remove(id)
            val todos = (0 until fs.numFiles()).filter { fs.fileSize(it) > 0 && !fs.filePath(it).contains(".pad") }
            val pegar = todos.filter { ehVideo(fs.filePath(it)) }.ifEmpty { todos }
            for (i in 0 until fs.numFiles()) h.filePriority(i, if (i in pegar) Priority.DEFAULT else Priority.IGNORE)
            escolhidos[id] = pegar
            val total = pegar.sumOf { fs.fileSize(it) }
            val maior = pegar.maxOfOrNull { fs.fileSize(it) } ?: 0L
            val livre = pasta().usableSpace
            // baixa no app e depois copia para a Galeria: precisa do total + o maior arquivo por um momento
            if (total + maior > livre - 300L * 1024 * 1024) {
                Motor.atualizar(id) { it.copy(estado = Motor.Estado.ERRO, msg = "Sem espaço: precisa de ${Motor.fmt(total + maior)} livres, tem ${Motor.fmt(livre)}") }
                remover(id); continue
            }
            h.resume()
            val nome = h.torrentFile()?.name()?.ifBlank { null }
            Motor.atualizar(id) { it.copy(estado = Motor.Estado.BAIXANDO, total = total, titulo = nome ?: it.titulo, msg = "") }
        }
    }

    private fun iniciarPoll() {
        if (poll?.isActive == true) return
        poll = scope.launch {
            while (isActive) {
                delay(1000)
                val ids = hashes.keys.toList()
                if (ids.isEmpty()) break
                for (id in ids) nativo.execute {
                    val item = Motor.itens.value.firstOrNull { it.id == id }
                    if (item == null || item.estado in setOf(Motor.Estado.CANCELADO, Motor.Estado.ERRO, Motor.Estado.PRONTO, Motor.Estado.JUNTANDO)) return@execute
                    val h = handle(id) ?: return@execute
                    val st = runCatching { h.status() }.getOrNull() ?: return@execute
                    if (id in metadados) {
                        if (h.torrentFile() != null) escolher()
                        else Motor.atualizar(id) { it.copy(msg = "Procurando quem tem o arquivo… ${st.numPeers()} conexões") }
                        return@execute
                    }
                    val feito = st.totalWantedDone(); val tot = st.totalWanted()
                    Motor.atualizar(id) { it.copy(estado = Motor.Estado.BAIXANDO, baixado = feito, total = tot, velocidade = st.downloadPayloadRate().toLong(),
                        conexoes = st.numPeers(), msg = "${st.numSeeds()} seeds") }
                    if (tot > 0 && feito >= tot) {
                        Motor.atualizar(id) { it.copy(estado = Motor.Estado.JUNTANDO, velocidade = 0, msg = "Movendo pra Galeria…") }
                        val fs = h.torrentFile()?.files()
                        val arqs = escolhidos[id].orEmpty().mapNotNull { i -> fs?.let { File(pasta(), it.filePath(i)) } }
                        scope.launch { pratGaleria(id, arqs) }
                    }
                }
            }
        }
    }

    private fun pratGaleria(id: Long, arqs: List<File>) {
        var ok = 0; val erros = ArrayList<String>(); var ultimo: String? = null
        for (f in arqs) {
            if (!f.exists()) { erros += "${f.name}: não encontrado"; continue }
            val ext = f.extension.lowercase().ifBlank { "mp4" }
            val uri = runCatching { Motor.criarNaGaleria(Motor.nomeArquivo(f.nameWithoutExtension, ext), Motor.mimeDe(ext)) }.getOrNull()
            if (uri == null) { erros += "${f.name}: não deu pra criar na Galeria"; continue }
            try {
                app.contentResolver.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o, 4 shl 20) } }
                Motor.liberar(uri); ok++; ultimo = uri.toString(); f.delete()
                Motor.atualizar(id) { it.copy(msg = "Movendo pra Galeria… $ok de ${arqs.size}") }
            } catch (e: Exception) { Motor.apagar(uri); erros += "${f.name}: ${e.message}" }
        }
        remover(id)
        Motor.atualizar(id) {
            it.copy(estado = if (ok > 0) Motor.Estado.PRONTO else Motor.Estado.ERRO, velocidade = 0, conexoes = 0, destino = ultimo,
                msg = if (erros.isEmpty()) "$ok vídeo(s) na Galeria (Filmes/Baixar Vídeo)" else "$ok na Galeria • " + erros.joinToString("; ").take(200))
        }
    }

    /** Tira o torrent da sessão e apaga o temporário. */
    private fun remover(id: Long) {
        val hex = hashes.remove(id); escolhidos.remove(id); Motor.aoCancelar.remove(id)
        if (hex != null) nativo.execute {
            runCatching { sessao?.find(Sha1Hash.parseHex(hex))?.takeIf { it.isValid() }?.let { h -> sessao?.remove(h, remove_flags_t.from_int(1)) } }
        }
    }
}
