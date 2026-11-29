package br.geracaoai.baixarvideo

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

private val Laranja = Color(0xFFFF5A36)
private val Fundo = Color(0xFF0B0B0F)
private val Cartao = Color(0xFF17171D)

class MainActivity : ComponentActivity() {
    private val compartilhado = MutableStateFlow<String?>(null)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Motor.init(this)
        receber(intent)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Laranja, background = Fundo, surface = Cartao)) {
                Surface(Modifier.fillMaxSize(), color = Fundo) { Tela(compartilhado) }
            }
        }
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); receber(i) }
    private fun receber(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND) i.getStringExtra(Intent.EXTRA_TEXT)?.let { compartilhado.value = it }
    }
}

private fun links(t: String) = (Regex("""magnet:\?[^\s"'<>]+""", RegexOption.IGNORE_CASE).findAll(t).map { it.value } +
    Regex("""https?://\S+""").findAll(t.replace(Regex("""magnet:\?[^\s"'<>]+""", RegexOption.IGNORE_CASE), " ")).map { it.value.trimEnd(')', ']', '.', ',', '"', '\'') })
    .distinct().toList()

@Composable
private fun Tela(compartilhado: MutableStateFlow<String?>) {
    val ctx = LocalContext.current
    var aba by remember { mutableIntStateOf(0) }
    val itens by Motor.itens.collectAsState()
    val notif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { if (Build.VERSION.SDK_INT >= 33) notif.launch(Manifest.permission.POST_NOTIFICATIONS) }
    val comp by compartilhado.collectAsState()
    LaunchedEffect(comp) {
        val t = comp ?: return@LaunchedEffect
        compartilhado.value = null
        links(t).forEach { Motor.baixar(ctx, it) }
        aba = 2
    }
    Scaffold(containerColor = Fundo, bottomBar = {
        NavigationBar(containerColor = Cartao) {
            NavigationBarItem(aba == 0, { aba = 0 }, { Icon(Icons.Default.Download, null) }, label = { Text("Baixar") })
            NavigationBarItem(aba == 1, { aba = 1 }, { Icon(Icons.Default.Language, null) }, label = { Text("Navegador") })
            val ativos = itens.count { it.estado in setOf(Motor.Estado.FILA, Motor.Estado.PREPARANDO, Motor.Estado.BAIXANDO, Motor.Estado.JUNTANDO) }
            NavigationBarItem(aba == 2, { aba = 2 }, { BadgedBox({ if (ativos > 0) Badge { Text("$ativos") } }) { Icon(Icons.Default.VideoLibrary, null) } }, label = { Text("Downloads") })
        }
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (aba) {
                0 -> AbaBaixar { aba = 2 }
                1 -> Navegador { aba = 2 }
                else -> AbaDownloads(itens)
            }
        }
    }
}

@Composable
private fun AbaBaixar(irDownloads: () -> Unit) {
    val ctx = LocalContext.current
    var texto by remember { mutableStateOf("") }
    val ls = remember(texto) { links(texto) }
    Column(Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Baixar Vídeo", fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Text("Cole o link do vídeo ou da página. Baixa com até 16 conexões ao mesmo tempo e salva direto na Galeria (Filmes/Baixar Vídeo).", color = Color(0xFFAAAAAA), fontSize = 14.sp)
        OutlinedTextField(texto, { texto = it }, Modifier.fillMaxWidth().heightIn(min = 110.dp, max = 190.dp), label = { Text("Links ou magnet (um ou vários)") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton({
                val c = ctx.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                texto = (texto + "\n" + c).trim()
            }, Modifier.weight(1f).height(52.dp)) { Icon(Icons.Default.ContentPaste, null); Spacer(Modifier.width(6.dp)); Text("Colar") }
            Button({ ls.forEach { Motor.baixar(ctx, it) }; texto = ""; irDownloads() }, Modifier.weight(1.4f).height(52.dp), enabled = ls.isNotEmpty()) {
                Icon(Icons.Default.Download, null); Spacer(Modifier.width(6.dp)); Text(if (ls.size > 1) "Baixar ${ls.size}" else "Baixar", fontSize = 17.sp)
            }
        }
        if (ls.any { it.startsWith("magnet:", true) }) Text("🧲 Magnet (torrent): baixa só os vídeos, sem limite de velocidade, e coloca na Galeria. A velocidade depende de quantas pessoas têm o arquivo (seeds).",
            color = Laranja, fontSize = 12.sp)
        Text("Dica: em qualquer app (navegador, Instagram, X…), toque em Compartilhar → Baixar Vídeo. Continua baixando com a tela apagada.",
            color = Color(0xFF888888), fontSize = 12.sp)
    }
}

@Composable
private fun AbaDownloads(itens: List<Motor.Item>) {
    val ctx = LocalContext.current
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Downloads", fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton({ Motor.limpar() }) { Text("Limpar concluídos") }
        }
        if (itens.isEmpty()) Text("Nada baixando. Cole um link na aba Baixar ou ache um vídeo no Navegador.", color = Color(0xFF888888))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
            items(itens, key = { it.id }) { i ->
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Cartao).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(i.titulo, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val linha = when (i.estado) {
                        Motor.Estado.FILA -> "Na fila"
                        Motor.Estado.PREPARANDO -> i.msg.ifBlank { "Preparando…" }
                        Motor.Estado.BAIXANDO -> buildString {
                            if (i.total > 0) append("${(i.prog * 100).toInt()}% • ${Motor.fmt(i.baixado)} de ${Motor.fmt(i.total)}") else append(Motor.fmt(i.baixado))
                            append(" • ${Motor.fmt(i.velocidade)}/s")
                            if (i.conexoes > 1) append(" • ${i.conexoes} conexões")
                            if (i.msg.isNotBlank()) append(" • ${i.msg}")
                        }
                        Motor.Estado.JUNTANDO -> i.msg
                        Motor.Estado.PRONTO -> "✓ ${Motor.fmt(i.total.coerceAtLeast(i.baixado))} • ${i.msg}"
                        Motor.Estado.ERRO -> "Falhou: ${i.msg}"
                        Motor.Estado.CANCELADO -> "Cancelado"
                    }
                    Text(linha, fontSize = 13.sp, color = when (i.estado) { Motor.Estado.ERRO -> Color(0xFFFF6B6B); Motor.Estado.PRONTO -> Color(0xFF6BE38A); else -> Color(0xFFBBBBBB) })
                    when (i.estado) {
                        Motor.Estado.BAIXANDO -> if (i.total > 0) LinearProgressIndicator({ i.prog }, Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
                        Motor.Estado.PREPARANDO, Motor.Estado.JUNTANDO -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        else -> {}
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (i.estado in setOf(Motor.Estado.FILA, Motor.Estado.PREPARANDO, Motor.Estado.BAIXANDO, Motor.Estado.JUNTANDO))
                            OutlinedButton({ Motor.cancelar(i.id) }) { Text("Cancelar") }
                        if (i.estado == Motor.Estado.PRONTO && i.destino != null)
                            Button({ runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(i.destino), "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } }) { Text("Assistir") }
                        if (i.estado == Motor.Estado.ERRO || i.estado == Motor.Estado.CANCELADO)
                            Button({ Motor.tentarDeNovo(i.id) }) { Text("Tentar de novo") }
                    }
                }
            }
        }
    }
}

private data class Achado(val url: String, val headers: Map<String, String>, val titulo: String)

/** Navegador: abre o site, dá play e os vídeos que a página carrega aparecem para baixar. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun Navegador(irDownloads: () -> Unit) {
    val ctx = LocalContext.current
    var endereco by remember { mutableStateOf("https://www.google.com") }
    val achados = remember { mutableStateListOf<Achado>() }
    var web by remember { mutableStateOf<WebView?>(null) }
    var podeVoltar by remember { mutableStateOf(false) }
    var titulo by remember { mutableStateOf("") }
    BackHandler(podeVoltar) { web?.goBack() }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton({ web?.goBack() }, enabled = podeVoltar) { Icon(Icons.Default.ArrowBack, "Voltar") }
            OutlinedTextField(endereco, { endereco = it }, Modifier.weight(1f), singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { web?.loadUrl(abrivel(endereco)) }))
            IconButton({ web?.reload() }) { Icon(Icons.Default.Refresh, "Recarregar") }
        }
        if (achados.isNotEmpty()) {
            Text("  ${achados.size} vídeo(s) nesta página — toque para baixar:", color = Laranja, fontSize = 13.sp)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 170.dp)) {
                items(achados.reversed(), key = { it.url }) { a ->
                    Row(Modifier.fillMaxWidth().clickable { Motor.baixar(ctx, a.url, a.titulo, a.headers); irDownloads() }.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Download, null, tint = Laranja); Spacer(Modifier.width(8.dp))
                        Text(a.url.substringAfterLast('/').substringBefore('?').ifBlank { a.url }, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(if (a.url.contains("m3u8", true)) "HLS" else "MP4", fontSize = 11.sp, color = Color(0xFF888888))
                    }
                }
            }
        }
        AndroidView({ c ->
            WebView(c).apply {
                settings.javaScriptEnabled = true; settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.setSupportMultipleWindows(false); settings.javaScriptCanOpenWindowsAutomatically = false
                CookieManager.getInstance().setAcceptCookie(true); CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                val ua = settings.userAgentString
                fun achou(u: String, req: Map<String, String>, pagina: String?) {
                    if (achados.any { it.url == u }) return
                    val h = LinkedHashMap<String, String>(); h["User-Agent"] = ua
                    (req["Referer"] ?: pagina)?.let { h["Referer"] = it }
                    req["Origin"]?.let { h["Origin"] = it }
                    CookieManager.getInstance().getCookie(u)?.let { h["Cookie"] = it }
                    post { if (achados.none { it.url == u }) achados.add(Achado(u, h, titulo)) }
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                        val u = req.url.toString()
                        if (ehVideo(u)) achou(u, req.requestHeaders, null)
                        return null
                    }
                    override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest) = !req.url.toString().startsWith("http")
                    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) { endereco = url; achados.clear() }
                    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) { podeVoltar = view.canGoBack(); endereco = url }
                    override fun onPageFinished(view: WebView, url: String) {
                        titulo = view.title.orEmpty()
                        view.evaluateJavascript("(function(){var r=[];document.querySelectorAll('video,video source').forEach(function(v){var s=v.currentSrc||v.src;if(s&&s.indexOf('blob:')!=0)r.push(s)});return JSON.stringify(r)})()") { res ->
                            runCatching { org.json.JSONArray(org.json.JSONTokener(res).nextValue() as? String ?: res) }.getOrNull()?.let { a ->
                                for (i in 0 until a.length()) a.optString(i).takeIf { it.startsWith("http") }?.let { achou(it, emptyMap(), url) }
                            }
                        }
                    }
                }
                // baixar pelo próprio navegador (link de download do site)
                setDownloadListener { u, _, _, mime, _ -> if (u.startsWith("http") && (mime.orEmpty().startsWith("video") || ehVideo(u))) { Motor.baixar(ctx, u, titulo, mapOf("User-Agent" to ua, "Referer" to (url ?: ""))); irDownloads() } }
                loadUrl(endereco); web = this
            }
        }, Modifier.fillMaxWidth().weight(1f))
    }
}

private fun ehVideo(u: String): Boolean {
    val l = u.lowercase().substringBefore('#'); val p = l.substringBefore('?')
    return Regex("""\.(mp4|m4v|mkv|webm|mov|m3u8|flv|3gp)$""").containsMatchIn(p) || l.contains("videoplayback") || l.contains("mime=video")
}

private fun abrivel(t: String): String {
    val s = t.trim()
    return when {
        s.startsWith("http://") || s.startsWith("https://") -> s
        s.contains('.') && !s.contains(' ') -> "https://$s"
        else -> "https://www.google.com/search?q=" + Uri.encode(s)
    }
}

/** Mantém baixando com a tela apagada; Wi-Fi em alto desempenho. */
class BaixarService : Service() {
    private var wl: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("dl", "Downloads", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, notif("Começando…", 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (wl == null) wl = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "baixarvideo:dl").apply { setReferenceCounted(false); acquire(6 * 3600_000L) }
        @Suppress("DEPRECATION")
        if (wifi == null) wifi = runCatching { (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "baixarvideo:dl").apply { setReferenceCounted(false); acquire() } }.getOrNull()
        scope.coroutineContext.cancelChildren()
        scope.launch {
            while (isActive) {
                delay(1000)
                val l = Motor.itens.value.filter { it.estado in setOf(Motor.Estado.FILA, Motor.Estado.PREPARANDO, Motor.Estado.BAIXANDO, Motor.Estado.JUNTANDO) }
                if (l.isEmpty()) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); break }
                val vel = l.sumOf { it.velocidade }
                val tot = l.filter { it.total > 0 }; val p = if (tot.isEmpty()) 0 else (tot.sumOf { it.baixado } * 100 / tot.sumOf { it.total }.coerceAtLeast(1)).toInt()
                getSystemService(NotificationManager::class.java).notify(1, notif("${l.size} vídeo(s) • ${Motor.fmt(vel)}/s" + if (p > 0) " • $p%" else "", p))
            }
        }
        return START_NOT_STICKY
    }

    private fun notif(t: String, p: Int): Notification {
        val abrir = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "dl").setSmallIcon(R.drawable.ic_stat).setContentTitle("Baixar Vídeo").setContentText(t)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(abrir).setProgress(100, p, p == 0).build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    override fun onDestroy() {
        scope.cancel()
        runCatching { wl?.takeIf { it.isHeld }?.release() }; runCatching { wifi?.takeIf { it.isHeld }?.release() }
        super.onDestroy()
    }

    companion object {
        fun iniciar(c: Context) { runCatching { c.startForegroundService(Intent(c, BaixarService::class.java)) } }
    }
}
