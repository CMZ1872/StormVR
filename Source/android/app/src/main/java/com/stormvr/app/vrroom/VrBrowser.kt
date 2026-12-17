package com.stormvr.app.vrroom

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Correções do navegador da Sala VR (WebView dentro do display virtual).
 *
 * O que quebrava "quase tudo":
 *  - links `intent://`, `market://`, `whatsapp://`, `mailto:`… caíam na página de erro ERR_UNKNOWN_URL_SCHEME;
 *  - `window.open` / pop-ups eram bloqueados (botões de login, "abrir em nova aba");
 *  - cookies de terceiros desligados (logins com Google/Facebook em outros sites);
 *  - vídeo em tela cheia não fazia nada (faltava onShowCustomView);
 *  - conteúdo protegido (Netflix, Spotify, Disney+…) era recusado (faltava liberar o DRM);
 *  - downloads eram ignorados;
 *  - o "Chrome 124" fixo no user agent fazia sites novos recusarem o navegador como antigo.
 *
 * Tudo o que aparece para o usuário é desenhado DENTRO da tela virtual (um aviso na parte de baixo), porque um Toast
 * fica na tela física do celular e não aparece no VR.
 */
class VrBrowser(
    private val ctx: Context,
    private val web: WebView,
    private val box: FrameLayout
) {
    companion object {
        private const val TAG = "StormVR/Browser"
        private const val FALLBACK_CHROME = "131.0.0.0"

        /** User agent de Chrome para Windows, mas com a versão REAL do WebView instalado (sites recusam versões velhas). */
        fun desktopUserAgent(ctx: Context): String {
            val ver = try {
                Regex("Chrome/([0-9.]+)").find(WebSettings.getDefaultUserAgent(ctx))?.groupValues?.get(1)
            } catch (_: Throwable) { null } ?: FALLBACK_CHROME
            return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$ver Safari/537.36"
        }

        private val WEB_SCHEMES = setOf("http", "https", "about", "data", "javascript", "blob", "file")
    }

    private val main = Handler(Looper.getMainLooper())
    private var fullscreenView: View? = null
    private var fullscreenCb: WebChromeClient.CustomViewCallback? = null

    private val banner = TextView(box.context).apply {
        setTextColor(Color.WHITE)
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(28, 14, 28, 14)
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        background = GradientDrawable().apply { setColor(Color.argb(225, 22, 13, 38)); cornerRadius = 36f; setStroke(3, Color.argb(200, 168, 85, 247)) }
        visibility = View.GONE
    }
    private val hideBanner = Runnable { banner.visibility = View.GONE }

    init {
        box.addView(banner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 40; leftMargin = 40; rightMargin = 40 })
    }

    /** Aviso dentro do VR (some sozinho). */
    fun notice(text: String, ms: Long = 4000L) {
        main.post {
            banner.text = text
            banner.visibility = View.VISIBLE
            banner.bringToFront()
            main.removeCallbacks(hideBanner)
            main.postDelayed(hideBanner, ms)
        }
    }

    /** Ajustes que valem para qualquer site. Chamar logo depois de criar o WebView. */
    fun applySettings() {
        web.settings.apply {
            javaScriptCanOpenWindowsAutomatically = true    // window.open: abre na própria tela (setSupportMultipleWindows = false)
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            databaseEnabled = true
            loadsImagesAutomatically = true
            userAgentString = desktopUserAgent(ctx)
        }
        try {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(web, true)        // logins "Entrar com Google/Facebook" em outros sites
        } catch (_: Throwable) { }
        web.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ -> download(url, userAgent, contentDisposition, mimeType) }
    }

    /** WebChromeClient com tela cheia de vídeo e liberação de DRM. */
    fun chromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            exitFullscreen()
            fullscreenView = view
            fullscreenCb = callback
            view.setBackgroundColor(Color.BLACK)
            box.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            banner.bringToFront()
            notice("Tela cheia: aperte Voltar (B) para sair.", 2500L)
        }

        override fun onHideCustomView() { exitFullscreen() }

        override fun onPermissionRequest(request: PermissionRequest) {
            // só o DRM (Widevine). Câmera/microfone ficam negados: a câmera já está com o ARCore e o pedido apareceria fora do VR.
            val ok = request.resources.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }
            if (ok.isNotEmpty()) request.grant(ok.toTypedArray()) else {
                request.deny()
                notice("O site pediu câmera/microfone: não disponível dentro da Sala VR.")
            }
        }
    }

    /** true se estava em tela cheia (o botão Voltar deve só sair dela). */
    fun exitFullscreen(): Boolean {
        val v = fullscreenView ?: return false
        fullscreenView = null
        try { box.removeView(v) } catch (_: Throwable) { }
        try { fullscreenCb?.onCustomViewHidden() } catch (_: Throwable) { }
        fullscreenCb = null
        return true
    }

    /**
     * Decide o que fazer com um link. true = o navegador NÃO deve carregar (já tratamos aqui).
     * Chamar de WebViewClient.shouldOverrideUrlLoading.
     */
    fun overrideUrl(view: WebView, url: String): Boolean {
        val uri = try { Uri.parse(url) } catch (_: Throwable) { return false }
        val scheme = (uri.scheme ?: "").lowercase()
        if (scheme in WEB_SCHEMES || scheme.isEmpty()) return false
        when (scheme) {
            "intent" -> {
                val intent = try { Intent.parseUri(url, Intent.URI_INTENT_SCHEME) } catch (_: Throwable) { null }
                val fallback = intent?.getStringExtra("browser_fallback_url")
                if (!fallback.isNullOrEmpty() && (fallback.startsWith("http://") || fallback.startsWith("https://"))) {
                    view.loadUrl(fallback); return true
                }
                val data = intent?.dataString
                if (data != null && (data.startsWith("http://") || data.startsWith("https://"))) { view.loadUrl(data); return true }
                // intent://host/path#Intent;scheme=https;... -> https://host/path
                val sch = intent?.scheme
                if (sch == "http" || sch == "https") {
                    val rebuilt = "$sch:" + url.substringAfter("intent:").substringBefore("#Intent")
                    view.loadUrl(rebuilt); return true
                }
                val pkg = intent?.`package`
                notice(if (pkg != null) "Este link só abre no app $pkg. Abra-o pela aba Aplicativos." else "Este link só abre em um aplicativo do celular.")
                return true
            }
            "market" -> {
                val id = uri.getQueryParameter("id")
                if (id != null) { view.loadUrl("https://play.google.com/store/apps/details?id=" + Uri.encode(id)); return true }
                notice("Link da Play Store não suportado aqui."); return true
            }
            "mailto", "tel", "sms", "geo" -> { notice("Links de $scheme não funcionam dentro da Sala VR."); return true }
            else -> { notice("Este link abre um aplicativo ($scheme://), que não roda dentro do navegador."); return true }
        }
    }

    /** Página de erro legível no VR (só para o documento principal; recursos que falham numa página não contam). */
    fun onMainFrameError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (!request.isForMainFrame) return
        val url = request.url?.toString() ?: ""
        val why = error.description?.toString() ?: "erro"
        val html = """<html><head><meta name="viewport" content="width=device-width"><style>
            body{background:#120a22;color:#eee;font-family:sans-serif;display:flex;align-items:center;justify-content:center;height:100vh;margin:0}
            div{max-width:70%;text-align:center}h1{color:#a855f7;font-size:2.2em}p{font-size:1.3em;color:#bbb;word-break:break-all}
            a{display:inline-block;margin-top:1em;padding:.6em 1.4em;background:#a855f7;color:#fff;border-radius:2em;text-decoration:none;font-size:1.3em}
            </style></head><body><div><h1>Não consegui abrir a página</h1><p>${escape(why)}</p><p>${escape(url)}</p>
            <a href="${escape(url)}">Tentar de novo</a></div></body></html>"""
        view.loadDataWithBaseURL(url, html, "text/html", "UTF-8", url)
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun download(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) { notice("Este download não é suportado (gerado pela própria página)."); return }
        try {
            val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val req = DownloadManager.Request(Uri.parse(url))
                .setMimeType(mimeType)
                .setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
            if (!userAgent.isNullOrEmpty()) req.addRequestHeader("User-Agent", userAgent)
            try { req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name) }
            catch (_: Throwable) { req.setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_DOWNLOADS, name) }
            (ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            notice("Baixando “$name” para a pasta Download.")
        } catch (t: Throwable) {
            Log.w(TAG, "download falhou", t)
            notice("Não consegui baixar: ${t.message}")
        }
    }
}
