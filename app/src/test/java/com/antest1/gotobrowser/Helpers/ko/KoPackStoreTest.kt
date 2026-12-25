package com.antest1.gotobrowser.Helpers.ko

import android.app.Application
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class KoPackStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val site = mutableMapOf<String, ByteArray>()
    private val asked = mutableListOf<String>()
    private val drops = mutableMapOf<String, Int>()
    private lateinit var root: File

    private val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val name = chain.request().url.pathSegments.last()
        asked += name
        drops[name]?.takeIf { it > 0 }?.let {
            drops[name] = it - 1
            throw IOException("dropped")
        }
        val body = site[name]
        // The real site answers a missing file with its start page and 200, not 404.
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body((body ?: "<html>".toByteArray()).toResponseBody("application/octet-stream".toMediaType())).build()
    }).build()

    @Before
    fun setUp() {
        root = folder.newFolder("ko")
    }

    private fun sha(b: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun publish(version: String, vararg packs: Pair<String, String>, extra: String? = null) {
        val scripts = mapOf("kcb-ko.js" to "loader $version", "kcb-ko-page.js" to "page", "apply.ps1" to "not for us")
        val all = mapOf("kcb-ko-index.json" to "{\"v\":1}") + packs
        site.clear()
        (scripts + all).forEach { (n, t) -> site[n] = t.toByteArray() }
        fun hashes(m: Map<String, String>) = JSONObject(m.mapValues { sha(it.value.toByteArray()) })
        val packsJson = hashes(all)
        if (extra != null) packsJson.put(extra, "0".repeat(64))
        val list = JSONObject().put("version", version).put("files", hashes(scripts)).put("packs", packsJson)
            .toString().toByteArray()
        site["manifest.json"] = list
        site["manifest.sig"] = Signature.getInstance("SHA256withRSA").run {
            initSign(keys.private)
            update(list)
            Base64.getEncoder().encode(sign())
        }
        asked.clear()
    }

    private fun update(installed: KoPackStore.Installed? = KoPackStore.readCurrent(root)) =
        KoPackStore.update(client, "https://example.invalid/kc3/", root, installed, keys.public, longArrayOf(0, 0)) { _, _ -> }

    private fun text(set: KoPackStore.Installed, name: String) = File(root, "files/" + set.files[name]).readText()

    @Test
    fun installsTheScriptsAndEveryPack() {
        publish("1.5.10", "kcb-ko-img-port.bin" to "port")
        val set = update()
        assertEquals("1.5.10", set.version)
        assertEquals(setOf("kcb-ko.js", "kcb-ko-page.js", "kcb-ko-index.json", "kcb-ko-img-port.bin"), set.files.keys)
        assertEquals("port", text(set, "kcb-ko-img-port.bin"))
        assertEquals(set, KoPackStore.readCurrent(root))
        assertFalse("apply.ps1" in asked)
    }

    @Test
    fun downloadsOnlyWhatChanged() {
        publish("1.5.10", "kcb-ko-img-port.bin" to "port", "kcb-ko-img-map.bin" to "map")
        update()
        publish("1.5.11", "kcb-ko-img-port.bin" to "port, redone", "kcb-ko-img-map.bin" to "map")
        val set = update()
        assertEquals(listOf("manifest.json", "manifest.sig", "kcb-ko.js", "kcb-ko-img-port.bin"), asked)
        assertEquals("port, redone", text(set, "kcb-ko-img-port.bin"))
        assertEquals("map", text(set, "kcb-ko-img-map.bin"))
    }

    @Test
    fun takesNothingWithoutTheRightSignature() {
        publish("1.5.10")
        val before = update()
        publish("1.5.11")
        site["manifest.json"] = String(site.getValue("manifest.json")).replace("1.5.11", "1.5.12").toByteArray()
        assertThrows(IOException::class.java) { update() }
        assertEquals(before, KoPackStore.readCurrent(root))
    }

    @Test
    fun keepsTheInstalledSetWhenAFileIsMissingOrWrong() {
        publish("1.5.10", "kcb-ko-img-port.bin" to "port")
        val before = update()
        publish("1.5.11", "kcb-ko-img-port.bin" to "new port", extra = "kcb-ko-img-gone.bin")
        assertThrows(IOException::class.java) { update() }
        assertEquals(before, KoPackStore.readCurrent(root))
        assertEquals("port", text(before, "kcb-ko-img-port.bin"))
        assertTrue(File(root, "files").listFiles()!!.none { it.name.endsWith(".part") })
        // What did arrive is not downloaded again.
        publish("1.5.11", "kcb-ko-img-port.bin" to "new port")
        update()
        assertFalse("kcb-ko-img-port.bin" in asked)
    }

    @Test
    fun aConnectionThatDropsIsTriedAgain() {
        publish("1.5.10", "kcb-ko-img-port.bin" to "port")
        drops += mapOf("manifest.sig" to 1, "kcb-ko-img-port.bin" to 2)
        assertEquals("port", text(update(), "kcb-ko-img-port.bin"))
        assertEquals(3, asked.count { it == "kcb-ko-img-port.bin" })
        assertEquals(1, asked.count { it == "kcb-ko-page.js" })
    }

    @Test
    fun givesUpWhenItKeepsFailing() {
        publish("1.5.10", "kcb-ko-img-port.bin" to "port")
        drops["kcb-ko-img-port.bin"] = 99
        assertThrows(IOException::class.java) { update() }
        assertEquals(3, asked.count { it == "kcb-ko-img-port.bin" })
        assertNull(KoPackStore.readCurrent(root))
    }

    @Test
    fun doesNotGoBackToAnOlderVersion() {
        publish("1.5.10")
        val before = update()
        publish("1.5.9")
        assertEquals(before, update())
        assertEquals(listOf("manifest.json", "manifest.sig"), asked)
        assertTrue(KoPackStore.compareVersions("1.5.10", "1.5.9") > 0)
        assertEquals(0, KoPackStore.compareVersions("1.6", "1.6.0"))
    }

    @Test
    fun refusesNamesThatLeaveTheFolder() {
        publish("1.5.10", extra = "kcb-ko-../../x")
        assertThrows(IOException::class.java) { update() }
        assertNull(KoPackStore.readCurrent(root))
    }

    @Test
    fun aDamagedListCountsAsNotInstalled() {
        publish("1.5.10")
        update()
        File(root, "current.json").writeText("{\"version\":")
        assertNull(KoPackStore.readCurrent(root))
    }

    @Test
    fun theLoaderRunsWithStandInsForTheExtension() {
        val js = KoPatch.buildScript("LOADER", "PAGE", KoPatch.FONT_NOTO)
        assertTrue(js.indexOf("PAGE") < js.indexOf("LOADER"))
        assertTrue(js.contains("\"koFont\":\"noto\""))
        assertTrue(KoPatch.buildScript("", "", KoPatch.FONT_DEFAULT).contains("\"koFont\":\"\""))
        assertTrue(js.contains("https:\\/\\/kcbko.briefing.local\\/") || js.contains("https://kcbko.briefing.local/"))
    }
}
