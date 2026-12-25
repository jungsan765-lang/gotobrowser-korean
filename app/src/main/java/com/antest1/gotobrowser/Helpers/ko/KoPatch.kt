package com.antest1.gotobrowser.Helpers.ko

import android.content.Context
import android.net.Uri
import android.util.Log
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.antest1.gotobrowser.R
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Korean in-game text and pictures (added in this fork; not part of the original GotoBrowser).
 *
 * The game's own files, requests and answers stay as they are. Two page scripts go into the game
 * frame at document start: they draw a text or a picture piece in Korean when they know it, and
 * leave the game's own Japanese otherwise. The scripts and their data ("packs") are downloaded by
 * [KoPackStore] and handed to the page from this app's folder under [HOST], an address that does
 * not exist outside the app.
 */
object KoPatch {
    const val PREF_ENABLED = "pref_mod_ko"
    const val PREF_FONT = "pref_mod_ko_font"
    const val FONT_DEFAULT = "pretendard"
    const val FONT_NOTO = "noto"

    private const val TAG = "GOTO-KO"
    const val HOST = "kcbko.briefing.local"
    private const val LOADER = "kcb-ko.js"
    private const val PAGE = "kcb-ko-page.js"

    /** Where the game frame lives: the game servers and ooi.moe. Checked again by path in the script. */
    private val ORIGINS = setOf(
        "https://*.kancolle-server.com", "http://*.kancolle-server.com", "https://ooi.moe"
    )

    /** The files the page now loaded may ask for; replaced only when a page is about to load. */
    @Volatile
    private var active: Map<String, File> = emptyMap()
    private var handler: ScriptHandler? = null
    private var handlerOwner: WebView? = null

    private fun pref(context: Context) = context.getSharedPreferences(
        context.getString(R.string.preference_key), Context.MODE_PRIVATE
    )

    @JvmStatic
    fun isEnabled(context: Context): Boolean = pref(context).getBoolean(PREF_ENABLED, false)

    @JvmStatic
    fun setEnabled(context: Context, enabled: Boolean) =
        pref(context).edit().putBoolean(PREF_ENABLED, enabled).apply()

    fun font(context: Context): String = pref(context).getString(PREF_FONT, FONT_DEFAULT) ?: FONT_DEFAULT

    fun setFont(context: Context, font: String) = pref(context).edit().putString(PREF_FONT, font).apply()

    /** Old system WebViews cannot run a script at document start; the game then stays Japanese. */
    fun isSupported(): Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    /** What a page loaded now would be drawn with; compared to tell whether a reload is needed. */
    fun wouldApply(context: Context): Boolean = isEnabled(context) && KoPackStore.isInstalled(context)

    /**
     * Sets up [webView] for the page about to load. Called on the main thread before each load,
     * so a switch, a font or newly downloaded packs apply together with that load.
     */
    @JvmStatic
    fun apply(webView: WebView) {
        if (handlerOwner === webView) handler?.remove()
        handler = null
        handlerOwner = null
        val context = webView.context.applicationContext
        if (!isEnabled(context) || !isSupported()) return
        val files = KoPackStore.installedFiles(context) ?: return
        try {
            val script = buildScript(files.getValue(LOADER).readText(), files.getValue(PAGE).readText(), font(context))
            active = files
            handler = WebViewCompat.addDocumentStartJavaScript(webView, script, ORIGINS)
            handlerOwner = webView
        } catch (e: Exception) {
            Log.e(TAG, "not applied: $e")
        }
    }

    /** Lets go of [webView], which is about to be destroyed; a newer one is left alone. */
    @JvmStatic
    fun release(webView: WebView) {
        if (handlerOwner !== webView) return
        handler = null
        handlerOwner = null
    }

    // The loader is written for a browser extension: it adds the page part as a <script> and reads
    // its files with chrome.runtime.getURL. Here the page part already runs in front of it, at a
    // moment when the page has no element to hold a <script> yet, so the loader is given small
    // stand-ins for both `chrome` and `document`.
    internal fun buildScript(loader: String, page: String, font: String): String {
        val base = JSONObject.quote("https://$HOST/")
        val option = JSONObject().put("koPatch", true).put("koFont", if (font == FONT_DEFAULT) "" else font)
        return "(() => { if (!/\\/kcs2\\/index\\.php$/.test(location.pathname)) return;\n" +
                page +
                "\n;((chrome, document) => {\n" + loader +
                "\n})({ runtime: { getURL: p => " + base + " + String(p).replace(/^kcb\\//, '') }, " +
                "storage: { local: { get: (k, cb) => cb({ kcbOpt: " + option + " }), set: () => {} } } }, " +
                "{ createElement: () => ({}), head: { appendChild: () => {} } });\n})();"
    }

    @JvmStatic
    fun owns(uri: Uri): Boolean = HOST == uri.host

    /** Answers a request for [HOST]; nothing for it ever goes to the network. */
    @JvmStatic
    fun serve(uri: Uri): WebResourceResponse {
        val name = uri.lastPathSegment.orEmpty()
        val headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store")
        val file = active[name]
        if (file != null) {
            try {
                val type = if (name.endsWith(".json")) "application/json" else "application/octet-stream"
                return WebResourceResponse(type, null, 200, "OK", headers, FileInputStream(file))
            } catch (e: IOException) {
                Log.e(TAG, "$name: $e")
            }
        }
        return WebResourceResponse("text/plain", null, 404, "Not Found", headers, ByteArrayInputStream(ByteArray(0)))
    }
}
