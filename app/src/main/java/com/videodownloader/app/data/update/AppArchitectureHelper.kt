package com.videodownloader.app.data.update

import android.content.Context
import android.os.Build
import com.videodownloader.app.data.engine.FfmpegRemuxer
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

enum class AppBuildVariant(
    val id: String,
    val shortLabel: String,
    val displayLabel: String,
) {
    UNIVERSAL("universal", "universal", "Universal (arm64-v8a + x86_64)"),
    ARM64_V8A("arm64-v8a", "arm64-v8a", "arm64-v8a (ARMv8)"),
    ARMEABI_V7A("armeabi-v7a", "armeabi-v7a", "armeabi-v7a (ARMv7)"),
    X86_64("x86_64", "x86_64", "x86_64"),
}

data class ApkAssetDescriptor(
    val name: String,
    val downloadUrl: String,
)

data class InstalledArchitectureInfo(
    val variant: AppBuildVariant,
    val packagedAbis: Set<String>,
    val deviceSupportedAbis: List<String>,
    val supportsNativeNm3u8: Boolean,
) {
    val variantDescription: String
        get() = when {
            variant == AppBuildVariant.UNIVERSAL && packagedAbis.isNotEmpty() ->
                "Universal (${packagedAbis.sorted().joinToString(" + ")})"
            else -> variant.displayLabel
        }

    val deviceAbisLabel: String
        get() = deviceSupportedAbis.ifEmpty { listOf("unknown") }.joinToString(", ")

    val runtimeAbiLabel: String
        get() = when {
            variant == AppBuildVariant.UNIVERSAL -> deviceSupportedAbis.firstOrNull()?.ifBlank { null } ?: variant.shortLabel
            else -> variant.shortLabel
        }
}

object AppArchitectureHelper {

    fun inspectInstalledArchitecture(context: Context): InstalledArchitectureInfo {
        val packagedAbis = readPackagedAbis(context)
        val deviceAbis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val nativeDirHint = runCatching {
            File(context.applicationInfo.nativeLibraryDir).name
        }.getOrNull()
        val isTranslatedArm = runCatching {
            FfmpegRemuxer.isRunningTranslatedArm(context)
        }.getOrDefault(false)
        return resolveFrom(
            packagedAbis = packagedAbis,
            deviceAbis = deviceAbis,
            nativeLibDirHint = nativeDirHint,
            isTranslatedArm = isTranslatedArm,
        )
    }

    fun readPackagedAbisFromApk(apkFile: File): Set<String> {
        if (!apkFile.exists() || !apkFile.isFile) return emptySet()
        return runCatching {
            ZipFile(apkFile).use { zip ->
                collectAbisFromZip(zip)
            }
        }.getOrDefault(emptySet())
    }

    private fun readPackagedAbis(context: Context): Set<String> {
        val out = linkedSetOf<String>()
        val paths = buildList {
            context.applicationInfo.sourceDir?.let(::add)
            context.applicationInfo.splitSourceDirs?.forEach(::add)
        }
        for (path in paths) {
            runCatching {
                ZipFile(File(path)).use { zip ->
                    out += collectAbisFromZip(zip)
                }
            }
        }
        return out
    }

    private fun collectAbisFromZip(zip: ZipFile): Set<String> {
        val abis = linkedSetOf<String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val name = entries.nextElement().name
            if (name.startsWith("lib/")) {
                val rest = name.removePrefix("lib/")
                val slash = rest.indexOf('/')
                if (slash > 0) {
                    abis += rest.substring(0, slash)
                }
            }
        }
        return abis
    }

    fun resolveFrom(
        packagedAbis: Set<String>,
        deviceAbis: List<String>,
        nativeLibDirHint: String? = null,
        isTranslatedArm: Boolean = false,
    ): InstalledArchitectureInfo {
        val normalizedPackaged = packagedAbis.filter { it.isNotBlank() }.toSet()
        val primaryDevice = deviceAbis.firstOrNull().orEmpty()

        val variant = when {
            normalizedPackaged.size > 1 -> AppBuildVariant.UNIVERSAL
            normalizedPackaged.size == 1 -> variantForAbi(normalizedPackaged.first()) ?: inferFromDevice(nativeLibDirHint, primaryDevice)
            else -> inferFromDevice(nativeLibDirHint, primaryDevice)
        }

        // N_m3u8DL-RE ships only as native arm64-v8a ELF; armeabi-v7a & x86_64 use the built-in Kotlin engine.
        val hasArm64AbiInPackage = normalizedPackaged.isEmpty() || normalizedPackaged.contains("arm64-v8a")
        val supportsNativeNm3u8 = !isTranslatedArm &&
            variant != AppBuildVariant.ARMEABI_V7A &&
            variant != AppBuildVariant.X86_64 &&
            hasArm64AbiInPackage &&
            primaryDevice == "arm64-v8a"

        return InstalledArchitectureInfo(
            variant = variant,
            packagedAbis = normalizedPackaged,
            deviceSupportedAbis = deviceAbis,
            supportsNativeNm3u8 = supportsNativeNm3u8,
        )
    }

    private fun variantForAbi(abi: String): AppBuildVariant? = when (abi.lowercase()) {
        "arm64-v8a" -> AppBuildVariant.ARM64_V8A
        "armeabi-v7a", "armeabi" -> AppBuildVariant.ARMEABI_V7A
        "x86_64" -> AppBuildVariant.X86_64
        else -> null
    }

    private fun inferFromDevice(nativeLibDirHint: String?, primaryDevice: String): AppBuildVariant {
        val hint = nativeLibDirHint?.lowercase().orEmpty()
        when (hint) {
            "arm64", "arm64-v8a" -> return AppBuildVariant.ARM64_V8A
            "arm", "armeabi-v7a", "armeabi" -> return AppBuildVariant.ARMEABI_V7A
            "x86_64" -> return AppBuildVariant.X86_64
        }
        return variantForAbi(primaryDevice) ?: AppBuildVariant.ARM64_V8A
    }

    fun selectApkAssetForVariant(
        info: InstalledArchitectureInfo,
        assets: List<JSONObject>,
    ): JSONObject? {
        val descriptors = assets.mapIndexedNotNull { idx, obj ->
            val name = obj.optString("name")
            val url = obj.optString("browser_download_url")
            if (name.lowercase().endsWith(".apk") && url.isNotBlank()) {
                idx to ApkAssetDescriptor(name, url)
            } else {
                null
            }
        }
        val selected = selectApkAssetDescriptorForVariant(info, descriptors.map { it.second }) ?: return null
        val matchedIndex = descriptors.firstOrNull { it.second == selected }?.first ?: return null
        return assets[matchedIndex]
    }

    fun selectApkAssetDescriptorForVariant(
        info: InstalledArchitectureInfo,
        assets: List<ApkAssetDescriptor>,
    ): ApkAssetDescriptor? {
        val apks = assets.filter { asset ->
            asset.name.lowercase().endsWith(".apk") && asset.downloadUrl.isNotBlank()
        }
        if (apks.isEmpty()) return null

        data class TaggedAsset(
            val asset: ApkAssetDescriptor,
            val lowerName: String,
            val isUniversal: Boolean,
            val isArm64: Boolean,
            val isArmeabiV7a: Boolean,
            val isX86_64: Boolean,
            val isGeneric: Boolean,
        )

        val tagged = apks.map { item ->
            val n = item.name.lowercase()
            val uni = n.contains("universal") || (n.contains("arm64") && n.contains("x86_64"))
            val arm64 = !uni && (n.contains("arm64-v8a") || n.contains("arm64") || n.contains("armv8") || n.contains("v8a"))
            val v7a = !uni && (n.contains("armeabi-v7a") || n.contains("armeabi") || n.contains("armv7") || n.contains("v7a"))
            val x64 = !uni && (n.contains("x86_64") || n.contains("x86-64") || (n.contains("x86") && !n.contains("arm")))
            val generic = !uni && !arm64 && !v7a && !x64
            TaggedAsset(item, n, uni, arm64, v7a, x64, generic)
        }

        val primary = info.deviceSupportedAbis.firstOrNull().orEmpty()
        val chosen = when (info.variant) {
            AppBuildVariant.UNIVERSAL -> {
                tagged.firstOrNull { it.isUniversal }
                    ?: tagged.firstOrNull { it.isGeneric }
                    ?: when (primary) {
                        "arm64-v8a" -> tagged.firstOrNull { it.isArm64 && (info.packagedAbis.isEmpty() || info.packagedAbis.contains("arm64-v8a")) }
                        "x86_64" -> tagged.firstOrNull { it.isX86_64 && (info.packagedAbis.isEmpty() || info.packagedAbis.contains("x86_64")) }
                        "armeabi-v7a" -> tagged.firstOrNull { it.isArmeabiV7a && (info.packagedAbis.isEmpty() || info.packagedAbis.contains("armeabi-v7a")) }
                        else -> null
                    }
            }
            AppBuildVariant.ARM64_V8A -> {
                tagged.firstOrNull { it.isArm64 }
                    ?: tagged.firstOrNull { it.isUniversal }
                    ?: tagged.firstOrNull { it.isGeneric }
            }
            AppBuildVariant.X86_64 -> {
                tagged.firstOrNull { it.isX86_64 }
                    ?: tagged.firstOrNull { it.isUniversal }
                    ?: tagged.firstOrNull { it.isGeneric }
            }
            AppBuildVariant.ARMEABI_V7A -> {
                tagged.firstOrNull { it.isArmeabiV7a }
                    ?: tagged.firstOrNull { it.isUniversal && (it.lowerName.contains("all") || it.lowerName.contains("4abi")) }
                    ?: tagged.firstOrNull { it.isGeneric }
            }
        }
        return chosen?.asset
    }

    fun isApkAbisCompatible(
        apkPackagedAbis: Set<String>,
        deviceSupportedAbis: List<String>,
    ): Boolean {
        if (apkPackagedAbis.isEmpty() || deviceSupportedAbis.isEmpty()) return true
        return apkPackagedAbis.any { it in deviceSupportedAbis }
    }
}
