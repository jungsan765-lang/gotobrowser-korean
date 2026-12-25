package com.antest1.gotobrowser.Helpers.ko

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.antest1.gotobrowser.Helpers.KcUtils
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Where the packs stand, for the settings row. */
data class KoPackState(
    /** Version of the installed packs, or null when there are none. */
    val version: String? = null,
    val busy: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val failed: Boolean = false
)

/**
 * Downloads the Korean packs and keeps them in the app's own folder.
 *
 * The list of files (manifest.json: name → SHA-256) is signed; without the right signature, or
 * with a version below the installed one, nothing is taken. Files are kept under their hash, so
 * only changed ones are downloaded, a cut-off download goes on where it stopped, and the files of
 * the page now loaded stay in place while newer ones arrive. current.json, written last and in one
 * step, names the installed set.
 */
object KoPackStore {
    private const val TAG = "GOTO-KO"
    private const val BASE_URL = "https://kancolle-briefing.pages.dev/kc3/"
    private const val MAX_LIST = 1L shl 20
    private const val MAX_FILE = 64L shl 20
    private val RECHECK_MS = TimeUnit.HOURS.toMillis(6)

    /** How long to wait before each new try of a request that failed. */
    private val PAUSES_MS = longArrayOf(1_000, 3_000, 8_000, 15_000)

    private val SCRIPTS = listOf("kcb-ko.js", "kcb-ko-page.js")
    private const val INDEX = "kcb-ko-index.json"
    private val PACK_NAME = Regex("^kcb-ko-[A-Za-z0-9_.\\-]+$")
    private val SHA256 = Regex("^[0-9a-f]{64}$")

    // RSA-3072. The private half stays with the maintainer of the packs.
    private const val KEY_MODULUS =
        "yRRLxu16Z8QsrUv/S5iV5UGwS2IU5Y+gpR23hwhjQQ1rRVboelWHWFi8uMAnY7yrPQgpj/+IYMxLggF86XxJFtbA2X7v1D/xS52bLt5yVjpb4ayxtV8CpjsWTRC5SJNCsILRD4MZD/X60DKZFNsN8xDGM0RSVOj965ojbh3olEtQn1ljdetQz8D2MfTdnhsvVdQCAcw0maKsMVKgROFG9/aBFsm958X+S72PsQXkZpmDRRWNLIBfz8FB5etcoAT5kywOQgxFwS4Nz2bFLMVEJVtdXvjPD2l834Mil9ObrSiZ7QtMRMUiaMix2M1b7AZXOHhpxl8yFY/AlblVuRhlxLfgSALwJbLwzczpCINpFxVubDGzgPBGWIwbCcINBDYGlpTwBizQOu+r8dBky6rrnBCx5uSD16VoHXVi5QyjcoEa27GTcCfvZA1Ku/GKyEzgN9iQukX1U1aPK9c3tpl4Aux0H8XHG865RhvD94hlUt3iWQFJ7lRki872dq05ipRp"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val state = MutableLiveData(KoPackState())
    private var loaded = false
    private var current: Installed? = null
    private var checking = false
    private var checkedAt = 0L

    /** Told on the main thread when packs were installed where there were none. */
    var onFirstInstall: (() -> Unit)? = null

    internal data class Installed(val version: String, val files: Map<String, String>)

    @JvmStatic
    fun getState(context: Context): LiveData<KoPackState> {
        load(context)
        return state
    }

    /** Not in the system's cloud backup (limited to 25 MB an app): it can always be downloaded again. */
    private fun root(context: Context) = File(context.applicationContext.noBackupFilesDir, "ko")
    private fun blob(root: File, sha: String) = File(File(root, "files"), sha)

    @Synchronized
    private fun load(context: Context): Installed? {
        if (!loaded) {
            loaded = true
            val root = root(context)
            current = readCurrent(root)?.takeIf { set -> set.files.values.all { blob(root, it).isFile } }
            post(KoPackState(version = current?.version))
        }
        return current
    }

    fun isInstalled(context: Context): Boolean = load(context) != null

    /** name → file of the installed set, or null when there is none. */
    fun installedFiles(context: Context): Map<String, File>? {
        val root = root(context)
        return load(context)?.files?.mapValues { blob(root, it.value) }
    }

    /** Checks for new packs when the patch is on and the last check was a while ago. */
    @JvmStatic
    fun checkIfDue(context: Context) {
        if (!KoPatch.isEnabled(context) || !KoPatch.isSupported()) return
        val due = synchronized(this) { checkedAt == 0L || System.currentTimeMillis() - checkedAt > RECHECK_MS }
        if (due) check(context)
    }

    /** Gets the current packs in the background; does nothing while already at it. */
    fun check(context: Context) {
        val app = context.applicationContext
        val before = load(app)
        synchronized(this) {
            if (checking) return
            checking = true
        }
        post(KoPackState(version = before?.version, busy = true))
        executor.execute {
            var failed = false
            try {
                val installed = update(client(), BASE_URL, root(app), before, key()) { done, total ->
                    post(KoPackState(version = before?.version, busy = true, done = done, total = total))
                }
                val first = synchronized(this) {
                    current = installed
                    (checkedAt == 0L).also { checkedAt = System.currentTimeMillis() }
                }
                // Only now: until a check succeeds, unknown files may be a download that was cut
                // off. Only once: the page now loaded can use no other set than these two.
                if (first) cleanUp(root(app), before, installed)
                if (before == null) mainHandler.post { onFirstInstall?.invoke() }
            } catch (e: Exception) {
                failed = true
                Log.e(TAG, "packs: $e")
            }
            synchronized(this) { checking = false }
            post(KoPackState(version = synchronized(this) { current }?.version, failed = failed))
        }
    }

    private fun post(value: KoPackState) {
        if (Looper.myLooper() == Looper.getMainLooper()) state.value = value else state.postValue(value)
    }

    private fun client(): OkHttpClient = KcUtils.getSharedHttpClient().newBuilder()
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun key(): PublicKey = KeyFactory.getInstance("RSA").generatePublic(
        RSAPublicKeySpec(BigInteger(1, Base64.decode(KEY_MODULUS, Base64.DEFAULT)), BigInteger.valueOf(65537))
    )

    // ---- the update itself, free of app state so that it can be tested

    private const val PART = ".part"

    /** Deletes the files that none of [sets] names. */
    internal fun cleanUp(root: File, vararg sets: Installed?) {
        val keep = sets.flatMapTo(mutableSetOf()) { it?.files?.values.orEmpty() }
        File(root, "files").listFiles()?.forEach { if (it.name !in keep) it.delete() }
    }

    /** An error that another try would only repeat: no space left, or not the listed file. */
    private class FinalException(message: String, cause: Throwable? = null) : IOException(message, cause)

    private inline fun <T> saving(work: () -> T): T = try {
        work()
    } catch (e: IOException) {
        throw FinalException("could not save: $e", e)
    }

    internal fun readCurrent(root: File): Installed? = try {
        val json = JSONObject(File(root, "current.json").readText())
        Installed(json.getString("version"), namesOf(json.getJSONObject("files"))).takeIf(::isComplete)
    } catch (e: Exception) {
        null
    }

    private fun namesOf(json: JSONObject): Map<String, String> =
        json.keys().asSequence().associateWith { json.getString(it) }

    private fun isComplete(set: Installed) =
        (SCRIPTS + INDEX).all { it in set.files } &&
                set.files.all { (name, sha) -> (name in SCRIPTS || PACK_NAME.matches(name)) && SHA256.matches(sha) }

    /** The part of the signed manifest this app uses: the two page scripts and every pack. */
    internal fun parseManifest(text: String): Installed {
        val json = JSONObject(text)
        val scripts = namesOf(json.getJSONObject("files")).filterKeys { it in SCRIPTS }
        val packs = namesOf(json.getJSONObject("packs")).filterKeys { PACK_NAME.matches(it) }
        return Installed(json.getString("version"), scripts + packs)
            .also { if (!isComplete(it)) throw IOException("manifest without the Korean packs") }
    }

    internal fun compareVersions(a: String, b: String): Int {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }

    internal fun update(
        client: OkHttpClient, base: String, root: File, installed: Installed?, key: PublicKey,
        pauses: LongArray = PAUSES_MS, onProgress: (done: Int, total: Int) -> Unit
    ): Installed {
        val wanted = retrying(pauses) { signedList(client, base, key) }
        // An older signed list served again is not taken.
        if (installed != null && compareVersions(wanted.version, installed.version) < 0) return installed

        val missing = wanted.files.filterValues { !blob(root, it).isFile }
        File(root, "files").mkdirs()
        missing.entries.forEachIndexed { i, (name, sha) ->
            onProgress(i, missing.size)
            retrying(pauses) { download(client, "$base$name?v=${wanted.version}", blob(root, sha), sha) }
        }
        if (wanted != installed) writeCurrent(root, wanted)
        return wanted
    }

    private fun signedList(client: OkHttpClient, base: String, key: PublicKey): Installed {
        val stamp = "?t=" + System.currentTimeMillis() / 1000
        val list = fetch(client, base + "manifest.json" + stamp, MAX_LIST)
        val signature = fetch(client, base + "manifest.sig" + stamp, MAX_LIST).toString(Charsets.US_ASCII)
        val ok = Signature.getInstance("SHA256withRSA").run {
            initVerify(key)
            update(list)
            verify(Base64.decode(signature.trim(), Base64.DEFAULT))
        }
        if (!ok) throw IOException("bad signature")
        return parseManifest(list.toString(Charsets.UTF_8))
    }

    /** A connection that drops for a moment, as a phone's does, does not end the whole download. */
    private fun <T> retrying(pauses: LongArray, work: () -> T): T {
        for (pause in pauses) {
            try {
                return work()
            } catch (e: FinalException) {
                throw e
            } catch (e: IOException) {
                Thread.sleep(pause)
            }
        }
        return work()
    }

    private fun writeCurrent(root: File, set: Installed) {
        val json = JSONObject().put("version", set.version).put("files", JSONObject(set.files))
        val part = File(root, "current.json$PART")
        FileOutputStream(part).use {
            it.write(json.toString().toByteArray())
            it.fd.sync()
        }
        val list = File(root, "current.json")
        // Replaces the old list in one step.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Files.move(part.toPath(), list.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } else if (!part.renameTo(list)) {
            throw IOException("could not save the list")
        }
    }

    private fun fetch(client: OkHttpClient, url: String, max: Long): ByteArray =
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            val body = response.body
            if (!response.isSuccessful || body == null) throw IOException("HTTP ${response.code}")
            val source = body.source()
            if (source.request(max + 1)) throw IOException("too large: $url")
            source.readByteArray()
        }

    private fun download(client: OkHttpClient, url: String, to: File, sha: String) {
        val part = File(to.path + PART)
        try {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                val body = response.body
                if (!response.isSuccessful || body == null) throw IOException("HTTP ${response.code}: $url")
                val digest = MessageDigest.getInstance("SHA-256")
                saving { FileOutputStream(part) }.use { out ->
                    val buffer = ByteArray(1 shl 16)
                    var size = 0L
                    body.byteStream().use { input ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            size += n
                            if (size > MAX_FILE) throw FinalException("too large: $url")
                            digest.update(buffer, 0, n)
                            saving { out.write(buffer, 0, n) }
                        }
                    }
                    saving { out.fd.sync() }
                }
                val got = digest.digest().joinToString("") { "%02x".format(it) }
                if (got != sha) throw FinalException("hash mismatch: $url")
            }
            if (!part.renameTo(to)) throw FinalException("could not save $to")
        } finally {
            part.delete()
        }
    }
}
