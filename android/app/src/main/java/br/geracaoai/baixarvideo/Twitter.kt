package br.geracaoai.baixarvideo

import okhttp3.Request
import org.json.JSONObject
import kotlin.math.PI

/**
 * Vídeos do X/Twitter SEM login: usa o endpoint público de incorporação do próprio X (o mesmo que mostra um post
 * dentro de outros sites — e o que sites como o ssstwitter usam). Funciona com posts públicos; posts protegidos ou
 * marcados como sensíveis podem não vir (aí o app segue o caminho normal).
 */
object Twitter {
    private val STATUS = Regex("""https?://(?:www\.|mobile\.)?(?:x|twitter|fxtwitter|vxtwitter|fixupx)\.com/[^/]+/status(?:es)?/(\d+)""", RegexOption.IGNORE_CASE)

    fun idDe(url: String): String? = STATUS.find(url)?.groupValues?.get(1)
    fun ehPost(url: String) = idDe(url) != null

    /** O "token" que o próprio widget de incorporação calcula: ((id / 1e15) * PI).toString(36) sem zeros e ponto. */
    internal fun token(id: String): String = jsBase36((id.toDouble() / 1e15) * PI).replace(Regex("(0+|\\.)"), "")

    /** Number.prototype.toString(36) do JavaScript (mesmo algoritmo do V8: para quando o número já fica identificado). */
    internal fun jsBase36(value: Double): String {
        val dig = "0123456789abcdefghijklmnopqrstuvwxyz"
        var integer = kotlin.math.floor(value); var fraction = value - integer
        var delta = 0.5 * (Math.nextUp(value) - value)
        delta = maxOf(Math.nextUp(0.0), delta)
        val frac = StringBuilder()
        if (fraction >= delta) {
            while (true) {
                fraction *= 36; delta *= 36
                val d = kotlin.math.floor(fraction).toInt()
                frac.append(dig[d]); fraction -= d
                if (fraction > 0.5 || (fraction == 0.5 && (d and 1) == 1)) {
                    if (fraction + delta > 1) {
                        // arredonda para cima, propagando o "vai um"
                        var i = frac.length - 1
                        while (true) {
                            if (i < 0) { integer += 1; break }
                            val c = dig.indexOf(frac[i]) + 1
                            if (c < 36) { frac.setCharAt(i, dig[c]); break }
                            frac.setLength(i); i--
                        }
                        break
                    }
                }
                if (fraction < delta) break
            }
        }
        val ip = java.math.BigDecimal(integer).toBigInteger().toString(36)
        return if (frac.isEmpty()) ip else "$ip.$frac"
    }

    data class Video(val url: String, val titulo: String)

    /** Vídeos do post (maior qualidade de cada um). Vazio = não deu (post privado/sensível/sem vídeo). */
    fun videos(url: String): List<Video> {
        val id = idDe(url) ?: return emptyList()
        val api = "https://cdn.syndication.twimg.com/tweet-result?id=$id&lang=pt&token=${token(id)}"
        val txt = Motor.http.newCall(Request.Builder().url(api).header("Accept", "application/json").build()).execute().use { r ->
            if (!r.isSuccessful) return emptyList(); r.body?.string() ?: return emptyList()
        }
        val j = runCatching { JSONObject(txt) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Video>()
        fun ler(t: JSONObject) {
            val nome = t.optJSONObject("user")?.optString("screen_name").orEmpty()
            val texto = t.optString("text").replace(Regex("""https?://t\.co/\S+"""), "").trim().take(80)
            val titulo = listOf(if (nome.isNotBlank()) "@$nome" else "", texto).filter { it.isNotBlank() }.joinToString(" - ").ifBlank { "X $id" }
            val mds = t.optJSONArray("mediaDetails") ?: return
            for (i in 0 until mds.length()) {
                val m = mds.optJSONObject(i) ?: continue
                if (m.optString("type") !in setOf("video", "animated_gif")) continue
                val vs = m.optJSONObject("video_info")?.optJSONArray("variants") ?: continue
                var melhor: String? = null; var br = -1
                for (k in 0 until vs.length()) {
                    val v = vs.optJSONObject(k) ?: continue
                    if (!v.optString("content_type").contains("mp4")) continue
                    val b = v.optInt("bitrate", 0)
                    if (b > br) { br = b; melhor = v.optString("url") }
                }
                melhor?.takeIf { it.startsWith("http") }?.let { out += Video(it, if (mds.length() > 1) "$titulo (${out.size + 1})" else titulo) }
            }
        }
        ler(j)
        j.optJSONObject("quoted_tweet")?.let { if (out.isEmpty()) ler(it) }
        return out
    }
}
