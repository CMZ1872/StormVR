package com.stormvr.app.vrroom

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Traz músicas para o StormSaber SEM mexer em Android/data (o Android 11+ esconde essa pasta do gerenciador de arquivos):
 *  - [importZip]: um .zip escolhido pelo seletor de arquivos do Android;
 *  - [downloadBeatSaver]: pelo código do mapa no BeatSaver (ex.: "25f" ou "1a2b3").
 * Os .zip vão para a pasta Playlists; o [SongLibrary] extrai sozinho na próxima vez que listar as músicas.
 * [done] sempre volta na thread principal, com uma mensagem para o usuário.
 */
object SongImport {
    private val main = Handler(Looper.getMainLooper())
    private const val MAX_BYTES = 200L * 1024 * 1024

    private fun safeName(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().take(90).ifEmpty { "musica" }

    fun importZip(ctx: Context, uri: Uri, done: (String) -> Unit) {
        val app = ctx.applicationContext
        thread(name = "song-import") {
            val msg = try {
                var name = "musica.zip"
                app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.let { name = it }
                }
                if (!name.lowercase().endsWith(".zip")) name += ".zip"
                val dst = File(SongLibrary.root(app), safeName(name.removeSuffix(".zip").removeSuffix(".ZIP")) + ".zip")
                val input = app.contentResolver.openInputStream(uri) ?: throw RuntimeException("não consegui abrir o arquivo")
                input.use { i -> dst.outputStream().use { o -> copyLimited(i, o) } }
                if (!looksLikeZip(dst)) { dst.delete(); throw RuntimeException("não é um arquivo .zip") }
                "Música importada: ${dst.nameWithoutExtension}"
            } catch (t: Throwable) {
                "Falha ao importar: ${t.message}"
            }
            main.post { done(msg) }
        }
    }

    /** [key] = código do mapa no BeatSaver (o que aparece na URL beatsaver.com/maps/<código>). */
    fun downloadBeatSaver(ctx: Context, key: String, done: (String) -> Unit) {
        val app = ctx.applicationContext
        val k = key.trim().substringAfterLast('/').lowercase()
        if (!Regex("[0-9a-f]{1,8}").matches(k)) { done("Código inválido: use o código do mapa (ex.: 25f)."); return }
        thread(name = "beatsaver") {
            val msg = try {
                val info = JSONObject(httpText("https://api.beatsaver.com/maps/id/$k"))
                val title = info.optJSONObject("metadata")?.let { m -> m.optString("songName") + " - " + m.optString("levelAuthorName") } ?: info.optString("name", k)
                val versions = info.optJSONArray("versions") ?: throw RuntimeException("mapa sem versões")
                var url: String? = null
                for (i in 0 until versions.length()) {
                    val v = versions.getJSONObject(i)
                    val u = v.optString("downloadURL")
                    if (u.isEmpty()) continue
                    if (url == null) url = u                                   // qualquer versão serve...
                    if (v.optString("state") == "Published") { url = u; break } // ...mas a publicada é a preferida

                }
                if (url.isNullOrEmpty()) throw RuntimeException("mapa sem arquivo para baixar")
                val dst = File(SongLibrary.root(app), safeName("$k ($title)") + ".zip")
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 20000; c.readTimeout = 60000; c.instanceFollowRedirects = true
                c.setRequestProperty("User-Agent", "StormVR")
                if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
                c.inputStream.use { i -> dst.outputStream().use { o -> copyLimited(i, o) } }
                if (!looksLikeZip(dst)) { dst.delete(); throw RuntimeException("o download não é um .zip") }
                "Baixada: $title"
            } catch (t: Throwable) {
                "Falha no BeatSaver: ${t.message}"
            }
            main.post { done(msg) }
        }
    }

    private fun httpText(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        c.setRequestProperty("User-Agent", "StormVR")
        val code = c.responseCode
        if (code == 404) throw RuntimeException("mapa não encontrado")
        if (code != 200) throw RuntimeException("HTTP $code")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun copyLimited(i: java.io.InputStream, o: java.io.OutputStream) {
        val buf = ByteArray(64 * 1024); var total = 0L
        while (true) {
            val n = i.read(buf); if (n < 0) break
            total += n; if (total > MAX_BYTES) throw RuntimeException("arquivo grande demais")
            o.write(buf, 0, n)
        }
    }

    private fun looksLikeZip(f: File): Boolean = try {
        f.inputStream().use { val b = ByteArray(2); it.read(b) == 2 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte() }
    } catch (_: Throwable) { false }
}
