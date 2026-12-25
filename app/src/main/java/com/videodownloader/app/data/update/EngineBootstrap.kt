package com.videodownloader.app.data.update

import android.content.Context
import android.os.Build
import android.util.Log
import com.videodownloader.app.data.engine.YtDlpEngine
import com.yausername.youtubedl_android.YoutubeDL
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * §8.1 / §8.4 EngineBootstrap:
 * Runs in Application.onCreate() BEFORE any engine initializes.
 * Applies staged engine updates, verifies SHA-256, runs smoke tests, and rolls back on failure.
 */
object EngineBootstrap {

    private const val TAG = "EngineBootstrap"
    private const val PREFS_NAME = "vidgrab_updates_bootstrap"
    private const val KEY_LAUNCH_BANNER = "launch_banner_msg"
    private const val KEY_YTDLP_PENDING_VER = "ytdlp_pending_ver"
    private const val KEY_YTDLP_PREV_VER = "ytdlp_prev_ver"

    data class BundledVersions(
        val newpipe: String,
        val nm3u8dlre: String,
        val ffmpeg: String,
        val ytdlpLibrary: String,
    )

    fun readBundledVersions(context: Context): BundledVersions {
        return runCatching {
            val raw = context.assets.open("engines.json").bufferedReader().use { it.readText() }
            val obj = JSONObject(raw)
            BundledVersions(
                newpipe = obj.optString("newpipe", "v0.27.0"),
                nm3u8dlre = obj.optString("nm3u8dlre", "v0.6.0-beta"),
                ffmpeg = obj.optString("ffmpeg", "9.0"),
                ytdlpLibrary = obj.optString("ytdlp_library", "0.18.1"),
            )
        }.getOrDefault(BundledVersions("v0.27.0", "v0.6.0-beta", "9.0", "0.18.1"))
    }

    fun getInstalledVersion(context: Context, componentId: String): String {
        val bundled = readBundledVersions(context)
        return when (componentId) {
            "newpipe" -> readCurrentManifestVersion(context, "newpipe") ?: bundled.newpipe
            "nm3u8dl_re" -> {
                if (!AppArchitectureHelper.inspectInstalledArchitecture(context).supportsNativeNm3u8) {
                    "Built-in Kotlin"
                } else {
                    readCurrentManifestVersion(context, "nm3u8dlre") ?: bundled.nm3u8dlre
                }
            }
            else -> YtDlpEngine.resolveInstalledVersion(context)
        }
    }

    private fun readCurrentManifestVersion(context: Context, engineFolder: String): String? {
        val manifest = File(context.filesDir, "engines/$engineFolder/current/manifest.json")
        if (!manifest.exists()) return null
        return runCatching { JSONObject(manifest.readText()).optString("version").ifBlank { null } }.getOrNull()
    }

    fun hasStagedUpdates(context: Context): Boolean {
        val stagingRoot = File(context.filesDir, "updates/staging")
        val hasStagedFiles = stagingRoot.exists() && stagingRoot.listFiles()?.any { compDir ->
            compDir.isDirectory && (compDir.listFiles()?.any { File(it, "staged.json").exists() } == true)
        } == true
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ytdlpStaged = !prefs.getString(KEY_YTDLP_PENDING_VER, null).isNullOrBlank()
        return hasStagedFiles || ytdlpStaged
    }

    fun countStagedUpdates(context: Context): Int {
        var count = 0
        val stagingRoot = File(context.filesDir, "updates/staging")
        if (stagingRoot.exists()) {
            stagingRoot.listFiles()?.forEach { compDir ->
                if (compDir.isDirectory && compDir.listFiles()?.any { File(it, "staged.json").exists() } == true) {
                    count++
                }
            }
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getString(KEY_YTDLP_PENDING_VER, null).isNullOrBlank()) count++
        return count
    }

    fun markYtDlpStaged(context: Context, newVersion: String, prevVersion: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_YTDLP_PENDING_VER, newVersion)
            .putString(KEY_YTDLP_PREV_VER, prevVersion)
            .apply()
    }

    fun consumeLaunchBannerMessage(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val msg = prefs.getString(KEY_LAUNCH_BANNER, null)
        if (msg != null) {
            prefs.edit().remove(KEY_LAUNCH_BANNER).apply()
        }
        return msg
    }

    /**
     * Runs synchronously/early during Application.onCreate() before engines are initialized (§8.4).
     */
    fun applyStagedOnBoot(context: Context) {
        val applied = mutableListOf<Pair<String, String>>() // (name, version)
        val rolledBack = mutableListOf<Pair<String, String>>() // (name, previousVersion)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // 1. yt-dlp self-updated by library: run smoke test if pending
        val ytdlpPending = prefs.getString(KEY_YTDLP_PENDING_VER, null)
        val ytdlpPrev = prefs.getString(KEY_YTDLP_PREV_VER, null) ?: "bundled"
        if (!ytdlpPending.isNullOrBlank()) {
            prefs.edit().remove(KEY_YTDLP_PENDING_VER).remove(KEY_YTDLP_PREV_VER).apply()
            val ok = runCatching {
                YoutubeDL.getInstance().init(context)
                val ytdlpBin = File(context.noBackupFilesDir, YtDlpEngine.YTDLP_RELATIVE_BIN)
                YtDlpEngine.readCachedYtDlpVersion(ytdlpBin) != null
            }.getOrDefault(false)
            if (ok) {
                applied += "yt-dlp" to ytdlpPending
            } else {
                // Roll back by deleting library's updated yt-dlp folder and stale version prefs (§8.1 / §8.4)
                runCatching {
                    File(context.noBackupFilesDir, YtDlpEngine.YTDLP_RELATIVE_DIR).deleteRecursively()
                }
                YtDlpEngine.clearYtDlpVersionPrefs(context)
                rolledBack += "yt-dlp" to ytdlpPrev
            }
        }

        // 2. Staged folder engines (nm3u8dlre, newpipe)
        val stagingRoot = File(context.filesDir, "updates/staging")
        if (stagingRoot.exists()) {
            stagingRoot.listFiles()?.forEach { compDir ->
                if (!compDir.isDirectory) return@forEach
                val engineKey = compDir.name
                if (engineKey == "nm3u8dlre" &&
                    !AppArchitectureHelper.inspectInstalledArchitecture(context).supportsNativeNm3u8
                ) {
                    compDir.deleteRecursively()
                    return@forEach
                }
                val versionDir = compDir.listFiles()?.firstOrNull { File(it, "staged.json").exists() } ?: return@forEach
                val stagedJson = runCatching { JSONObject(File(versionDir, "staged.json").readText()) }.getOrNull()
                if (stagedJson == null) {
                    versionDir.deleteRecursively()
                    return@forEach
                }

                val version = stagedJson.optString("version")
                val expectedSha = stagedJson.optString("sha256")
                val payloadName = stagedJson.optString("payloadFile")
                val probeMode = stagedJson.optString("probe", "direct")
                val prevVer = getInstalledVersion(context, if (engineKey == "nm3u8dlre") "nm3u8dl_re" else engineKey)

                val payloadFile = File(versionDir, payloadName)
                if (!payloadFile.exists() || !verifySha256(payloadFile, expectedSha)) {
                    Log.w(TAG, "Staged SHA-256 verification failed for $engineKey")
                    versionDir.deleteRecursively()
                    rolledBack += displayEngineName(engineKey) to prevVer
                    return@forEach
                }

                val enginesCompDir = File(context.filesDir, "engines/$engineKey").apply { mkdirs() }
                val currentDir = File(enginesCompDir, "current")
                val prevDir = File(enginesCompDir, "previous")
                if (prevDir.exists()) prevDir.deleteRecursively()
                if (currentDir.exists()) currentDir.renameTo(prevDir)

                // Move staged dir -> current
                if (!versionDir.renameTo(currentDir)) {
                    versionDir.copyRecursively(currentDir, overwrite = true)
                    versionDir.deleteRecursively()
                }

                // Write manifest.json and probe_mode
                File(currentDir, "manifest.json").writeText(
                    JSONObject().apply {
                        put("version", version)
                        put("appliedAt", System.currentTimeMillis())
                    }.toString()
                )
                if (engineKey == "nm3u8dlre") {
                    File(currentDir, "probe_mode").writeText(probeMode)
                    File(currentDir, payloadName).setExecutable(true, false)
                } else if (engineKey == "newpipe") {
                    // Android 14+ requires dynamically loaded code to be read-only (§8.1)
                    File(currentDir, payloadName).setReadOnly()
                }

                // Smoke test
                val smokeOk = when (engineKey) {
                    "nm3u8dlre" -> testExecBinary(File(currentDir, payloadName), probeMode == "linker64")
                    "newpipe" -> runCatching {
                        val jar = File(currentDir, payloadName)
                        jar.setReadOnly()
                        val cl = dalvik.system.DexClassLoader(jar.absolutePath, context.codeCacheDir.absolutePath, null, context.classLoader)
                        cl.loadClass("org.schabi.newpipe.extractor.NewPipe") != null
                    }.getOrDefault(false)
                    else -> true
                }

                if (smokeOk) {
                    applied += displayEngineName(engineKey) to version
                } else {
                    currentDir.deleteRecursively()
                    if (prevDir.exists()) prevDir.renameTo(currentDir)
                    rolledBack += displayEngineName(engineKey) to prevVer
                }
            }
        }

        // Delete previous engine backups older than 7 days (§8.4)
        val sevenDaysAgo = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        File(context.filesDir, "engines").listFiles()?.forEach { compDir ->
            val prev = File(compDir, "previous")
            if (prev.exists() && prev.lastModified() < sevenDaysAgo) {
                prev.deleteRecursively()
            }
        }

        // Record launch snackbar message per Design §10
        val banner = when {
            rolledBack.isNotEmpty() -> {
                val (_, prev) = rolledBack.first()
                "Update failed — rolled back to $prev"
            }
            applied.size == 1 -> {
                val (name, ver) = applied.first()
                "$name updated to $ver"
            }
            applied.size > 1 -> "${applied.size} engines updated"
            else -> null
        }
        if (banner != null) {
            prefs.edit().putString(KEY_LAUNCH_BANNER, banner).apply()
        }
    }

    private fun displayEngineName(key: String) = when (key) {
        "nm3u8dlre" -> "N_m3u8DL-RE"
        "newpipe" -> "NewPipe Extractor"
        else -> key
    }

    /** §8.1 Exec probe for N_m3u8DL-RE. Returns "direct", "linker64", or null if neither works. */
    fun probeNm3u8Binary(context: Context, file: File): String? {
        val cacheKey = "probe_${Build.VERSION.SDK_INT}_${Build.FINGERPRINT}"
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        file.setExecutable(true, false)

        if (testExecBinary(file, useLinker = false)) {
            prefs.edit().putString(cacheKey, "direct").apply()
            return "direct"
        }
        if (testExecBinary(file, useLinker = true)) {
            prefs.edit().putString(cacheKey, "linker64").apply()
            return "linker64"
        }
        return null
    }

    private fun testExecBinary(file: File, useLinker: Boolean): Boolean {
        return runCatching {
            val cmd = if (useLinker) listOf("/system/bin/linker64", file.absolutePath, "--version")
            else listOf(file.absolutePath, "--version")
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            val exit = proc.waitFor()
            exit == 0 || out.isNotBlank()
        }.getOrDefault(false)
    }

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            var n: Int
            while (input.read(buf).also { n = it } != -1) {
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedHex: String): Boolean {
        if (expectedHex.isBlank()) return false
        val cleanExpected = expectedHex.removePrefix("sha256:").trim().lowercase()
        val actual = runCatching { sha256Hex(file).lowercase() }.getOrNull() ?: return false
        return actual == cleanExpected
    }
}
