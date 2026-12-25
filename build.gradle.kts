import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipInputStream

plugins {
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
}

// ---------------------------------------------------------------------------
// FFmpeg Detailed Gradle Build Configuration
// ---------------------------------------------------------------------------
// Execution Mode (auto by default):
//   - No custom compile parameters -> Download prebuilt binaries from GitHub Release
//     (akashskypatel/ffmpeg-kit-builders) with zero Docker / toolchain requirement.
//   - Any custom compile parameter (profile, codecs, filters, libs, cflags, ABIs, etc.)
//     or -PffmpegBuildFromSource=true -> Compile custom FFmpeg & FFmpegKit via Docker
//     (override with -PnativeBuildViaDocker=false on Linux/macOS hosts).
//
// Precedence (highest to lowest):
//   1. Individual Gradle CLI properties (-PffmpegBundle, -PffmpegLicense, -PffmpegDecoders, ...)
//      (supports both camelCase e.g. -PffmpegDecoders=... and dotted e.g. -Pffmpeg.decoders=...)
//   2. Explicit config file (-PffmpegConfigFile=/path/to/ffmpeg-kit.properties)
//   3. Auto-discovered host project config when loaded via includeBuild:
//        <hostRoot>/gradle/ffmpeg-kit.properties (checked at ../../gradle/ffmpeg-kit.properties)
//   4. Built-in profile preset (-PffmpegProfile=audio-only | audio-minimal | default)
//   5. Upstream default preset (video_hw + gpl, downloaded from GitHub Release)
// ---------------------------------------------------------------------------

val supportedBundles = setOf(
    "base",
    "audio",
    "audio_ai",
    "video",
    "video_hw",
    "video_ai_cpu",
    "video_ai_gpu",
    "video_hw_ai_cpu",
    "video_hw_ai_gpu",
    "full"
)
val releasePrebuiltBundles = setOf("base", "audio", "video", "video_hw", "full")
val supportedLicenses = setOf("lgpl", "gpl")

// System libraries that FFmpeg ./configure autodetects even when disabled in runner.sh.
val autodetectSystemLibs = setOf(
    "alsa", "mediacodec", "openssl",
    "d3d11va", "d3d12va", "dxva2", "schannel", "mediafoundation",
    "avfoundation", "appkit", "coreimage", "metal", "securetransport", "videotoolbox",
    "vaapi", "vdpau", "vulkan", "cuda", "nvenc", "cuvid", "amf", "qsv", "opencl",
    "sdl2", "sndio", "xlib", "libxcb"
)

// Static libraries hardcoded by third_party/ffmpeg-kit-builders/FFmpegKit/CMakeLists.txt.
val requiredStaticFfmpegLibs = setOf(
    "avdevice", "avfilter", "avformat", "avcodec", "swresample", "swscale", "avutil"
)

fun resolveGitHeadCommit(repoDir: File): String {
    val dotGit = File(repoDir, ".git")
    if (!dotGit.exists()) return "unknown"
    val gitDir = if (dotGit.isDirectory) {
        dotGit
    } else {
        val line = dotGit.readText().trim()
        if (!line.startsWith("gitdir:")) return "unknown"
        val raw = line.removePrefix("gitdir:").trim()
        val resolved = File(raw)
        if (resolved.isAbsolute) resolved else File(repoDir, raw).canonicalFile
    }
    val headFile = File(gitDir, "HEAD")
    if (!headFile.isFile) return "unknown"
    val headContent = headFile.readText().trim()
    if (!headContent.startsWith("ref:")) return headContent
    val refPath = headContent.removePrefix("ref:").trim()
    val refFile = File(gitDir, refPath)
    if (refFile.isFile) return refFile.readText().trim()
    val packedRefs = File(gitDir, "packed-refs")
    if (packedRefs.isFile) {
        packedRefs.readLines().forEach { line ->
            if (!line.startsWith("#") && !line.startsWith("^")) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 2 && parts[1] == refPath) return parts[0]
            }
        }
    }
    return "unknown"
}

fun resolveBuilderReleaseVersion(buildersDir: File): String {
    val changelog = File(buildersDir, "CHANGELOG.md")
    if (changelog.isFile) {
        val versionRegex = Regex("""^##\s+Version\s+([0-9][^\s]*)""")
        changelog.useLines { lines ->
            lines.forEach { line ->
                val m = versionRegex.find(line.trim())
                if (m != null) {
                    val v = m.groupValues[1]
                    return if (v.startsWith("v")) v else "v$v"
                }
            }
        }
    }
    return "v0.11.3"
}

fun sha256Short(text: String, length: Int = 12): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }.take(length)
}

fun splitCsv(value: String): List<String> =
    value.split(',', ';', '\n', '\r')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

fun splitShellArgs(raw: String): List<String> {
    if (raw.isBlank()) return emptyList()
    val result = mutableListOf<String>()
    val current = StringBuilder()
    var inSingle = false
    var inDouble = false
    var escaped = false

    for (ch in raw) {
        when {
            escaped -> {
                current.append(ch)
                escaped = false
            }
            ch == '\\' && !inSingle -> {
                current.append(ch)
                escaped = true
            }
            ch == '\'' && !inDouble -> {
                inSingle = !inSingle
                current.append(ch)
            }
            ch == '"' && !inSingle -> {
                inDouble = !inDouble
                current.append(ch)
            }
            ch.isWhitespace() && !inSingle && !inDouble -> {
                if (current.isNotEmpty()) {
                    result.add(current.toString())
                    current.clear()
                }
            }
            else -> current.append(ch)
        }
    }
    if (inSingle || inDouble) {
        throw GradleException("Unclosed quote in extraConfigureFlags: $raw")
    }
    if (current.isNotEmpty()) {
        result.add(current.toString())
    }
    return result
}

fun normalizeAndroidAbi(raw: String): String = when (raw.trim().lowercase()) {
    "aarch64", "arm64", "arm64-v8a" -> "aarch64"
    "armv7a", "arm", "armeabi-v7a" -> "armv7a"
    "x86_64" -> "x86_64"
    else -> throw GradleException(
        "Unsupported Android ABI '$raw' (supported: aarch64/arm64-v8a, armv7a/armeabi-v7a, x86_64)"
    )
}

fun parseBool(raw: String, fallback: Boolean): Boolean =
    when (raw.trim().lowercase()) {
        "" -> fallback
        "true", "1", "yes", "y" -> true
        "false", "0", "no", "n" -> false
        else -> throw GradleException("Invalid boolean value '$raw' (expected true|false)")
    }

val audioOnlyProfileDefaults = mapOf(
    "bundle" to "base",
    "license" to "lgpl",
    "small" to "false",
    "buildFromSource" to "true",
    "disableEverything" to "true",
    "disableAutodetect" to "true",
    "disableNetwork" to "true",
    "disableHwaccels" to "true",
    "disableDevices" to "true",
    "disablePrograms" to "true",
    "enableLibs" to "libmp3lame,libopus,libvorbis,libsoxr",
    "disableLibs" to listOf(
        "openssl", "alsa", "mediacodec",
        "d3d11va", "d3d12va", "dxva2", "schannel", "mediafoundation",
        "avfoundation", "appkit", "coreimage", "metal", "securetransport", "videotoolbox"
    ).joinToString(","),
    "protocols" to "file,pipe,fd",
    "decoders" to listOf(
        "pcm_s16le", "pcm_s16be", "pcm_s24le", "pcm_s24be", "pcm_s32le", "pcm_s32be",
        "pcm_u8", "pcm_f32le", "pcm_f32be", "pcm_f64le", "pcm_f64be", "pcm_alaw", "pcm_mulaw",
        "mp3", "mp3float", "mp2", "mp2float",
        "aac", "aac_latm", "flac", "alac",
        "vorbis", "libvorbis", "opus", "libopus",
        "wmav1", "wmav2", "wmalossless", "wmapro",
        "ape", "wavpack", "amrnb", "amrwb", "ac3", "eac3", "dts",
        "adpcm_ms", "adpcm_ima_wav"
    ).joinToString(","),
    "encoders" to listOf(
        "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le", "pcm_f64le",
        "flac", "aac", "alac", "libmp3lame", "libopus", "libvorbis"
    ).joinToString(","),
    "demuxers" to listOf(
        "wav", "mp3", "flac", "ogg", "aac", "mov", "matroska", "asf", "aiff", "caf",
        "ape", "wv", "amr", "ac3", "eac3",
        "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le", "pcm_f64le", "pcm_u8"
    ).joinToString(","),
    "muxers" to listOf(
        "wav", "mp3", "flac", "ogg", "opus", "adts", "ipod", "mp4", "matroska", "aiff", "caf",
        "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le", "pcm_f64le", "null"
    ).joinToString(","),
    "parsers" to "mpegaudio,aac,aac_latm,flac,opus,vorbis,ac3",
    "bsfs" to "aac_adtstoasc,mp3_header_decompress",
    "filters" to listOf(
        "abuffer", "abuffersink", "aformat", "anull", "aresample",
        "asetnsamples", "asetpts", "asetrate", "atrim", "apad", "atempo",
        "volume", "pan", "channelmap", "channelsplit", "amerge", "amix",
        "silencedetect", "ebur128", "astats",
        "highpass", "lowpass", "bandpass", "equalizer", "compand", "loudnorm",
        "anullsrc", "anullsink", "sine"
    ).joinToString(",")
)

// Minimal audio-only preset: native FFmpeg codecs only (zero external codec libs) for smallest footprint.
val audioMinimalProfileDefaults = mapOf(
    "bundle" to "base",
    "license" to "lgpl",
    "small" to "true",
    "buildFromSource" to "true",
    "disableEverything" to "true",
    "disableAutodetect" to "true",
    "disableNetwork" to "true",
    "disableHwaccels" to "true",
    "disableDevices" to "true",
    "disablePrograms" to "true",
    "enableLibs" to "",
    "disableLibs" to listOf(
        "openssl", "alsa", "mediacodec",
        "d3d11va", "d3d12va", "dxva2", "schannel", "mediafoundation",
        "avfoundation", "appkit", "coreimage", "metal", "securetransport", "videotoolbox"
    ).joinToString(","),
    "protocols" to "file,pipe,fd",
    "decoders" to "pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le,mp3,mp3float,aac,flac,alac,vorbis,opus",
    "encoders" to "pcm_s16le,pcm_f32le,flac,aac",
    "demuxers" to "wav,mp3,flac,ogg,aac,mov,matroska,pcm_s16le,pcm_f32le",
    "muxers" to "wav,flac,ogg,mp4,pcm_s16le,pcm_f32le,null",
    "parsers" to "mpegaudio,aac,flac,opus,vorbis",
    "bsfs" to "aac_adtstoasc,mp3_header_decompress",
    "filters" to "abuffer,abuffersink,aformat,anull,aresample,atrim,volume,pan,channelsplit,amerge,amix,ebur128,astats,highpass,lowpass,bandpass"
)

fun profilePresetFor(profileName: String): Map<String, String> = when (profileName.lowercase()) {
    "", "default" -> emptyMap()
    "audio-only", "audio_only" -> audioOnlyProfileDefaults
    "audio-minimal", "audio_minimal" -> audioMinimalProfileDefaults
    else -> throw GradleException(
        "Unknown ffmpegProfile '$profileName' (supported: default, audio-only, audio-minimal)"
    )
}

val parentGradleConfig: Map<String, String> = run {
    val parent = gradle.parent ?: return@run emptyMap()
    if (parent.extra.has("ffmpegKitConfig")) {
        @Suppress("UNCHECKED_CAST")
        (parent.extra["ffmpegKitConfig"] as? Map<*, *>)
            ?.entries
            ?.associate { (k, v) -> k.toString().removePrefix("ffmpeg.") to (v?.toString()?.trim() ?: "") }
            ?: emptyMap()
    } else {
        emptyMap()
    }
}

val explicitConfigFilePath = providers.gradleProperty("ffmpegConfigFile").orNull?.trim().orEmpty()
val autoParentConfigFile = if (gradle.parent != null) {
    listOf(
        layout.projectDirectory.file("../../gradle/ffmpeg-kit.properties").asFile,
        layout.projectDirectory.file("../gradle/ffmpeg-kit.properties").asFile
    ).firstOrNull { it.isFile }
} else {
    null
}

val resolvedConfigFile: File? = when {
    explicitConfigFilePath.isNotEmpty() -> {
        val cfgFile = File(explicitConfigFilePath).let {
            if (it.isAbsolute) it else layout.projectDirectory.file(explicitConfigFilePath).asFile
        }
        if (!cfgFile.isFile) {
            throw GradleException("Configured ffmpegConfigFile does not exist: ${cfgFile.absolutePath}")
        }
        cfgFile
    }
    autoParentConfigFile != null -> autoParentConfigFile
    else -> null
}

val fileProps = Properties().apply {
    if (resolvedConfigFile != null) {
        resolvedConfigFile.inputStream().use { load(it) }
    }
}

val ffmpegProfile = providers.gradleProperty("ffmpegProfile").orNull?.trim()
    ?: providers.gradleProperty("ffmpeg.profile").orNull?.trim()
    ?: parentGradleConfig["profile"]
    ?: fileProps.getProperty("ffmpeg.profile")?.trim()
    ?: ""

val buildersDirFile = layout.projectDirectory.dir("third_party/ffmpeg-kit-builders").asFile
val ffmpegSubmoduleCommit = resolveGitHeadCommit(layout.projectDirectory.asFile)
val ffmpegBuildersCommit = resolveGitHeadCommit(buildersDirFile)
val defaultReleaseVersion = resolveBuilderReleaseVersion(buildersDirFile)

data class PlatformOverrides(
    val enableLibs: List<String>,
    val disableLibs: List<String>,
    val extraConfigureFlags: List<String>
) {
    fun isEmpty(): Boolean = enableLibs.isEmpty() && disableLibs.isEmpty() && extraConfigureFlags.isEmpty()
}

data class ResolvedFfmpegConfig(
    val profile: String,
    val bundle: String,
    val license: String,
    val nonfree: Boolean,
    val small: Boolean,
    val debugBuild: Boolean,
    val hasCustomCompileParams: Boolean,
    val buildFromSource: Boolean,
    val sourceMode: String, // "release" or "source"
    val disableEverything: Boolean,
    val disableAutodetect: Boolean,
    val disableNetwork: Boolean,
    val disableHwaccels: Boolean,
    val disableDevices: Boolean,
    val disablePrograms: Boolean,
    val enableLibs: List<String>,
    val disableLibs: List<String>,
    val protocols: List<String>,
    val disableProtocols: List<String>,
    val decoders: List<String>,
    val disableDecoders: List<String>,
    val encoders: List<String>,
    val disableEncoders: List<String>,
    val demuxers: List<String>,
    val disableDemuxers: List<String>,
    val muxers: List<String>,
    val disableMuxers: List<String>,
    val parsers: List<String>,
    val disableParsers: List<String>,
    val bsfs: List<String>,
    val disableBsfs: List<String>,
    val filters: List<String>,
    val disableFilters: List<String>,
    val extraConfigureFlags: List<String>,
    val cflags: String,
    val cxxflags: String,
    val ldflags: String,
    val ffmpegVersion: String,
    val ffmpegRepo: String,
    val ffmpegSourceDir: String,
    val androidAbis: List<String>,
    val linuxArch: String,
    val windowsArch: String,
    val macosArch: String,
    val platformOverrides: Map<String, PlatformOverrides>,
    val configureFlagsList: List<String>,
    val configureFlags: String,
    val aarName: String,
    val configHash: String
) {
    fun toNativeEnv(): LinkedHashMap<String, String> = linkedMapOf(
        "FFMPEG_KIT_BUNDLE" to bundle,
        "FFMPEG_KIT_LICENSE" to license,
        "FFMPEG_KIT_NONFREE" to nonfree.toString(),
        "FFMPEG_KIT_SMALL" to small.toString(),
        "FFMPEG_KIT_DEBUG_BUILD" to debugBuild.toString(),
        "FFMPEG_KIT_BUILD_FROM_SOURCE" to buildFromSource.toString(),
        "FFMPEG_KIT_ENABLE_LIBS" to enableLibs.joinToString(","),
        "FFMPEG_KIT_DISABLE_LIBS" to disableLibs.joinToString(","),
        "FFMPEG_KIT_FF_FLAGS" to configureFlags,
        "FFMPEG_KIT_CFLAGS" to cflags,
        "FFMPEG_KIT_CXXFLAGS" to cxxflags,
        "FFMPEG_KIT_FFMPEG_VERSION" to ffmpegVersion,
        "FFMPEG_KIT_FFMPEG_REPO" to ffmpegRepo,
        "FFMPEG_KIT_FFMPEG_SOURCE_DIR" to ffmpegSourceDir,
        "FFMPEG_KIT_ANDROID_ABIS" to androidAbis.joinToString(","),
        "FFMPEG_KIT_LINUX_ARCH" to linuxArch,
        "FFMPEG_KIT_WINDOWS_ARCH" to windowsArch,
        "FFMPEG_KIT_MACOS_ARCH" to macosArch,
        "FFMPEG_KIT_CONFIG_HASH" to configHash
    ).apply {
        platformOverrides.forEach { (platform, ov) ->
            val pUpper = platform.uppercase()
            if (ov.enableLibs.isNotEmpty()) put("FFMPEG_KIT_${pUpper}_ENABLE_LIBS", ov.enableLibs.joinToString(","))
            if (ov.disableLibs.isNotEmpty()) put("FFMPEG_KIT_${pUpper}_DISABLE_LIBS", ov.disableLibs.joinToString(","))
            if (ov.extraConfigureFlags.isNotEmpty()) put("FFMPEG_KIT_${pUpper}_EXTRA_FF_FLAGS", ov.extraConfigureFlags.joinToString(" "))
        }
    }
}

fun buildFfmpegConfig(
    profileName: String,
    forceDefaults: Map<String, String>? = null
): ResolvedFfmpegConfig {
    val preset = forceDefaults ?: profilePresetFor(profileName)

    fun setting(camelKey: String, dotKey: String, fallback: String = ""): String {
        if (forceDefaults != null) {
            return providers.gradleProperty(camelKey).orNull?.trim()
                ?: providers.gradleProperty("ffmpeg.$dotKey").orNull?.trim()
                ?: preset[dotKey]
                ?: fallback
        }
        return providers.gradleProperty(camelKey).orNull?.trim()
            ?: providers.gradleProperty("ffmpeg.$dotKey").orNull?.trim()
            ?: parentGradleConfig[dotKey]
            ?: parentGradleConfig[camelKey]
            ?: fileProps.getProperty("ffmpeg.$dotKey")?.trim()
            ?: fileProps.getProperty(camelKey)?.trim()
            ?: preset[dotKey]
            ?: fallback
    }

    fun flag(camelKey: String, dotKey: String, fallback: Boolean = false): Boolean =
        parseBool(setting(camelKey, dotKey, fallback.toString()), fallback)

    val bundle = setting("ffmpegBundle", "bundle", "video_hw").lowercase()
    if (bundle !in supportedBundles) {
        throw GradleException(
            "Unsupported ffmpegBundle '$bundle' (supported: ${supportedBundles.sorted().joinToString(", ")})"
        )
    }

    val license = setting("ffmpegLicense", "license", "gpl").lowercase()
    if (license !in supportedLicenses) {
        throw GradleException("Unsupported ffmpegLicense '$license' (supported: lgpl, gpl)")
    }

    val nonfree = flag("ffmpegNonfree", "nonfree", false)
    val small = flag("ffmpegSmall", "small", false)
    val debugBuild = flag("ffmpegDebugBuild", "debugBuild", false)

    val disableEverything = flag("ffmpegDisableEverything", "disableEverything", false)
    val disableAutodetect = flag("ffmpegDisableAutodetect", "disableAutodetect", false)
    val disableNetwork = flag("ffmpegDisableNetwork", "disableNetwork", false)
    val disableHwaccels = flag("ffmpegDisableHwaccels", "disableHwaccels", false)
    val disableDevices = flag("ffmpegDisableDevices", "disableDevices", false)
    val disablePrograms = flag("ffmpegDisablePrograms", "disablePrograms", false)

    val enableLibs = splitCsv(setting("ffmpegEnableLibs", "enableLibs"))
    val disableLibs = splitCsv(setting("ffmpegDisableLibs", "disableLibs"))
    val protocols = splitCsv(setting("ffmpegProtocols", "protocols"))
    val disableProtocols = splitCsv(setting("ffmpegDisableProtocols", "disableProtocols"))
    val decoders = splitCsv(setting("ffmpegDecoders", "decoders"))
    val disableDecoders = splitCsv(setting("ffmpegDisableDecoders", "disableDecoders"))
    val encoders = splitCsv(setting("ffmpegEncoders", "encoders"))
    val disableEncoders = splitCsv(setting("ffmpegDisableEncoders", "disableEncoders"))
    val demuxers = splitCsv(setting("ffmpegDemuxers", "demuxers"))
    val disableDemuxers = splitCsv(setting("ffmpegDisableDemuxers", "disableDemuxers"))
    val muxers = splitCsv(setting("ffmpegMuxers", "muxers"))
    val disableMuxers = splitCsv(setting("ffmpegDisableMuxers", "disableMuxers"))
    val parsers = splitCsv(setting("ffmpegParsers", "parsers"))
    val disableParsers = splitCsv(setting("ffmpegDisableParsers", "disableParsers"))
    val bsfs = splitCsv(setting("ffmpegBsfs", "bsfs"))
    val disableBsfs = splitCsv(setting("ffmpegDisableBsfs", "disableBsfs"))
    val filters = splitCsv(setting("ffmpegFilters", "filters"))
    val disableFilters = splitCsv(setting("ffmpegDisableFilters", "disableFilters"))
    val extraConfigureFlags = splitShellArgs(setting("ffmpegExtraConfigureFlags", "extraConfigureFlags"))

    val cflags = setting("ffmpegCflags", "cflags")
    val cxxflags = setting("ffmpegCxxflags", "cxxflags")
    val ldflags = setting("ffmpegLdflags", "ldflags")
    val ffmpegVersion = setting("ffmpegVersion", "version")
    val ffmpegRepo = setting("ffmpegRepo", "repo")
    val ffmpegSourceDir = setting("ffmpegSourceDir", "sourceDir")

    val defaultAndroidAbis = listOf("aarch64", "armv7a", "x86_64")
    val androidAbisRaw = splitCsv(setting("ffmpegAndroidAbis", "androidAbis", defaultAndroidAbis.joinToString(",")))
    val androidAbis = androidAbisRaw.map(::normalizeAndroidAbi).distinct()
    if (androidAbis.isEmpty()) {
        throw GradleException("ffmpegAndroidAbis cannot be empty")
    }
    val linuxArch = setting("ffmpegLinuxArch", "linuxArch", "x86_64").lowercase()
    val windowsArch = setting("ffmpegWindowsArch", "windowsArch", "x86_64").lowercase()
    val macosArch = setting("ffmpegMacosArch", "macosArch", "aarch64").lowercase()

    val platformOverrides = listOf("android", "windows", "linux", "macos").associateWith { p ->
        val pCap = p.replaceFirstChar { it.uppercase() }
        PlatformOverrides(
            enableLibs = splitCsv(setting("ffmpeg${pCap}EnableLibs", "$p.enableLibs")),
            disableLibs = splitCsv(setting("ffmpeg${pCap}DisableLibs", "$p.disableLibs")),
            extraConfigureFlags = splitShellArgs(setting("ffmpeg${pCap}ExtraConfigureFlags", "$p.extraConfigureFlags"))
        )
    }

    // Forward autodetected system libs from disableLibs to FFmpeg ./configure as --disable-<lib>,
    // because upstream scripts/function.sh disable_library() does not emit --disable-* flags.
    val configureDisabledSystemLibs = disableLibs
        .map { it.lowercase() }
        .filter { it in autodetectSystemLibs }
        .distinct()

    val configureFlagsList = buildList {
        if (disableEverything) add("--disable-everything")
        if (disableAutodetect) add("--disable-autodetect")
        if (disableNetwork) add("--disable-network")
        if (disableHwaccels) add("--disable-hwaccels")
        if (disableDevices) add("--disable-devices")
        if (disablePrograms) add("--disable-programs")
        configureDisabledSystemLibs.forEach { add("--disable-$it") }
        protocols.forEach { add("--enable-protocol=$it") }
        disableProtocols.forEach { add("--disable-protocol=$it") }
        decoders.forEach { add("--enable-decoder=$it") }
        disableDecoders.forEach { add("--disable-decoder=$it") }
        encoders.forEach { add("--enable-encoder=$it") }
        disableEncoders.forEach { add("--disable-encoder=$it") }
        demuxers.forEach { add("--enable-demuxer=$it") }
        disableDemuxers.forEach { add("--disable-demuxer=$it") }
        muxers.forEach { add("--enable-muxer=$it") }
        disableMuxers.forEach { add("--disable-muxer=$it") }
        parsers.forEach { add("--enable-parser=$it") }
        disableParsers.forEach { add("--disable-parser=$it") }
        bsfs.forEach { add("--enable-bsf=$it") }
        disableBsfs.forEach { add("--disable-bsf=$it") }
        filters.forEach { add("--enable-filter=$it") }
        disableFilters.forEach { add("--disable-filter=$it") }
        if (ldflags.isNotEmpty()) {
            add("--extra-ldflags=\"$ldflags\"")
        }
        addAll(extraConfigureFlags)
    }

    // Guard against disabling core static FFmpeg libraries hardcoded in FFmpegKit/CMakeLists.txt.
    val allExtraFlags = configureFlagsList + platformOverrides.values.flatMap { it.extraConfigureFlags }
    val forbiddenFlags = allExtraFlags.filter { f ->
        requiredStaticFfmpegLibs.any { lib -> f == "--disable-$lib" }
    }.distinct()
    if (forbiddenFlags.isNotEmpty()) {
        throw GradleException(
            "Forbidden FFmpeg configure flag(s) ${forbiddenFlags.joinToString(", ")}: " +
                "FFmpegKit/CMakeLists.txt statically links all 7 core FFmpeg libraries (${requiredStaticFfmpegLibs.joinToString(", ")}). " +
                "Use --disable-devices instead of --disable-avdevice."
        )
    }

    val configureFlags = configureFlagsList.joinToString(" ")

    val hasCustomCompileParams = enableLibs.isNotEmpty() ||
        disableLibs.isNotEmpty() ||
        configureFlagsList.isNotEmpty() ||
        cflags.isNotEmpty() ||
        cxxflags.isNotEmpty() ||
        ldflags.isNotEmpty() ||
        ffmpegVersion.isNotEmpty() ||
        ffmpegRepo.isNotEmpty() ||
        ffmpegSourceDir.isNotEmpty() ||
        nonfree ||
        debugBuild ||
        bundle !in releasePrebuiltBundles ||
        androidAbis != defaultAndroidAbis ||
        linuxArch != "x86_64" ||
        windowsArch != "x86_64" ||
        macosArch != "aarch64" ||
        platformOverrides.values.any { !it.isEmpty() }

    val buildFromSourceRaw = setting("ffmpegBuildFromSource", "buildFromSource", "auto").lowercase()
    val buildFromSource = when (buildFromSourceRaw) {
        "true", "1", "yes", "y" -> true
        "false", "0", "no", "n" -> false
        "auto", "" -> hasCustomCompileParams
        else -> throw GradleException("Invalid ffmpegBuildFromSource='$buildFromSourceRaw' (expected auto|true|false)")
    }
    val sourceMode = if (buildFromSource) "source" else "release"

    val debugSuffix = if (debugBuild) "-debug" else ""
    val smallSuffix = if (small) "-small" else ""
    val aarName = "bundle-${bundle}-shared${debugSuffix}${smallSuffix}-${license}-release.aar"

    val canonicalConfigText = buildString {
        appendLine("sourceMode=$sourceMode")
        appendLine("repoCommit=$ffmpegSubmoduleCommit")
        appendLine("buildersCommit=$ffmpegBuildersCommit")
        appendLine("bundle=$bundle")
        appendLine("license=$license")
        appendLine("nonfree=$nonfree")
        appendLine("small=$small")
        appendLine("debugBuild=$debugBuild")
        appendLine("buildFromSource=$buildFromSource")
        appendLine("enableLibs=${enableLibs.sorted().joinToString(",")}")
        appendLine("disableLibs=${disableLibs.sorted().joinToString(",")}")
        appendLine("configureFlags=$configureFlags")
        appendLine("cflags=$cflags")
        appendLine("cxxflags=$cxxflags")
        appendLine("ldflags=$ldflags")
        appendLine("ffmpegVersion=$ffmpegVersion")
        appendLine("ffmpegRepo=$ffmpegRepo")
        appendLine("ffmpegSourceDir=$ffmpegSourceDir")
        appendLine("androidAbis=${androidAbis.joinToString(",")}")
        appendLine("linuxArch=$linuxArch")
        appendLine("windowsArch=$windowsArch")
        appendLine("macosArch=$macosArch")
        platformOverrides.toSortedMap().forEach { (p, ov) ->
            if (!ov.isEmpty()) {
                appendLine("$p.enableLibs=${ov.enableLibs.sorted().joinToString(",")}")
                appendLine("$p.disableLibs=${ov.disableLibs.sorted().joinToString(",")}")
                appendLine("$p.extraConfigureFlags=${ov.extraConfigureFlags.joinToString(" ")}")
            }
        }
    }
    val configHash = sha256Short(canonicalConfigText, 12)

    return ResolvedFfmpegConfig(
        profile = profileName,
        bundle = bundle,
        license = license,
        nonfree = nonfree,
        small = small,
        debugBuild = debugBuild,
        hasCustomCompileParams = hasCustomCompileParams,
        buildFromSource = buildFromSource,
        sourceMode = sourceMode,
        disableEverything = disableEverything,
        disableAutodetect = disableAutodetect,
        disableNetwork = disableNetwork,
        disableHwaccels = disableHwaccels,
        disableDevices = disableDevices,
        disablePrograms = disablePrograms,
        enableLibs = enableLibs,
        disableLibs = disableLibs,
        protocols = protocols,
        disableProtocols = disableProtocols,
        decoders = decoders,
        disableDecoders = disableDecoders,
        encoders = encoders,
        disableEncoders = disableEncoders,
        demuxers = demuxers,
        disableDemuxers = disableDemuxers,
        muxers = muxers,
        disableMuxers = disableMuxers,
        parsers = parsers,
        disableParsers = disableParsers,
        bsfs = bsfs,
        disableBsfs = disableBsfs,
        filters = filters,
        disableFilters = disableFilters,
        extraConfigureFlags = extraConfigureFlags,
        cflags = cflags,
        cxxflags = cxxflags,
        ldflags = ldflags,
        ffmpegVersion = ffmpegVersion,
        ffmpegRepo = ffmpegRepo,
        ffmpegSourceDir = ffmpegSourceDir,
        androidAbis = androidAbis,
        linuxArch = linuxArch,
        windowsArch = windowsArch,
        macosArch = macosArch,
        platformOverrides = platformOverrides,
        configureFlagsList = configureFlagsList,
        configureFlags = configureFlags,
        aarName = aarName,
        configHash = configHash
    )
}

val activeConfig = buildFfmpegConfig(ffmpegProfile)
val audioOnlyConfig = if (ffmpegProfile.equals("audio-only", ignoreCase = true) || ffmpegProfile.equals("audio_only", ignoreCase = true)) {
    activeConfig
} else {
    buildFfmpegConfig("audio-only", forceDefaults = audioOnlyProfileDefaults)
}

val ffmpegBundle = activeConfig.bundle
val ffmpegLicense = activeConfig.license
val ffmpegSmall = activeConfig.small
val ffmpegBuildFromSource = activeConfig.buildFromSource
val ffmpegEnableLibs = activeConfig.enableLibs.joinToString(",")
val ffmpegDisableLibs = activeConfig.disableLibs.joinToString(",")
val ffmpegConfigureFlags = activeConfig.configureFlags
val ffmpegAarName = activeConfig.aarName
val ffmpegConfigHash = activeConfig.configHash
val ffmpegAarFile = layout.projectDirectory.file("ffmpeg-aar-wrapper/libs/$ffmpegAarName").asFile

val linuxJnaDirName = if (activeConfig.linuxArch == "aarch64") "linux-aarch64" else "linux-x86-64"
val windowsJnaDirName = if (activeConfig.windowsArch == "aarch64") "win32-aarch64" else "win32-x86-64"
val macosJnaDirName = if (activeConfig.macosArch == "x86_64") "darwin-x86-64" else "darwin-aarch64"

val nativeArtifactPaths = mapOf(
    "linux" to layout.projectDirectory.file("shared/src/jvmMain/resources/$linuxJnaDirName/libffmpegkit.so").asFile.absolutePath,
    "windows" to layout.projectDirectory.file("shared/src/jvmMain/resources/$windowsJnaDirName/ffmpegkit.dll").asFile.absolutePath,
    "macos" to layout.projectDirectory.file("shared/src/jvmMain/resources/$macosJnaDirName/libffmpegkit.dylib").asFile.absolutePath,
    "android" to ffmpegAarFile.absolutePath
)

val hostOsName = System.getProperty("os.name").lowercase()
val isWindowsHost = hostOsName.contains("win")
val isMacHost = hostOsName.contains("mac") || hostOsName.contains("darwin")
val hostNativeKey = when {
    isMacHost -> "macos"
    isWindowsHost -> "windows"
    else -> "linux"
}

val buildNativeFlag = parseBool(providers.gradleProperty("buildNative").orNull.orEmpty(), false)
val requireAllNativeFlag = parseBool(providers.gradleProperty("requireAllNativeLibs").orNull.orEmpty(), false)
val verifyNativeFingerprintFlag = parseBool(
    providers.gradleProperty("verifyNativeFingerprint").orNull.orEmpty(),
    ffmpegBuildFromSource
)

fun resolveScriptSetting(camelKey: String, dotKey: String, fallback: String = ""): String =
    providers.gradleProperty(camelKey).orNull?.trim()
        ?: providers.gradleProperty("ffmpeg.$dotKey").orNull?.trim()
        ?: parentGradleConfig[dotKey]
        ?: parentGradleConfig[camelKey]
        ?: fileProps.getProperty("ffmpeg.$dotKey")?.trim()
        ?: fileProps.getProperty(camelKey)?.trim()
        ?: fallback

val nativeTargetsValue = resolveScriptSetting("nativeTargets", "nativeTargets")
// When custom compile parameters are provided, Docker is used by default (except native macOS builds).
val nativeViaDockerValue = parseBool(
    resolveScriptSetting("nativeBuildViaDocker", "nativeBuildViaDocker", (!isMacHost).toString()),
    !isMacHost
)
val nativeDockerImageValue = resolveScriptSetting(
    "nativeDockerImage",
    "nativeDockerImage",
    "ghcr.io/sor2171/ffmpeg-kit-builders-dev:latest"
)
val ffmpegDepsRepoValue = resolveScriptSetting("ffmpegDepsRepo", "depsRepo")
val ffmpegReleaseRepoValue = resolveScriptSetting("ffmpegReleaseRepo", "releaseRepo", "akashskypatel/ffmpeg-kit-builders")
val ffmpegReleaseVersionValue = resolveScriptSetting("ffmpegReleaseVersion", "releaseVersion", defaultReleaseVersion)
val ffmpegKeepPrebuiltValue = parseBool(resolveScriptSetting("ffmpegKeepPrebuilt", "keepPrebuilt", "false"), false)
val ffmpegSkipToolchainSetupValue = parseBool(resolveScriptSetting("ffmpegSkipToolchainSetup", "skipToolchainSetup", "false"), false)
val ffmpegDryRunValue = parseBool(resolveScriptSetting("ffmpegDryRun", "dryRun", "false"), false)

extra["ffmpegBundle"] = ffmpegBundle
extra["ffmpegLicense"] = ffmpegLicense
extra["ffmpegSmall"] = ffmpegSmall
extra["ffmpegBuildFromSource"] = ffmpegBuildFromSource
extra["ffmpegSourceMode"] = activeConfig.sourceMode
extra["ffmpegEnableLibs"] = ffmpegEnableLibs
extra["ffmpegDisableLibs"] = ffmpegDisableLibs
extra["ffmpegConfigureFlags"] = ffmpegConfigureFlags
extra["ffmpegAarName"] = ffmpegAarName
extra["ffmpegAarFile"] = ffmpegAarFile
extra["ffmpegConfigHash"] = ffmpegConfigHash
extra["ffmpegSubmoduleCommit"] = ffmpegSubmoduleCommit
extra["ffmpegBuildersCommit"] = ffmpegBuildersCommit

val repoDir = layout.projectDirectory.asFile
val repoAbsPathForDocker = repoDir.absolutePath.replace('\\', '/')
val envTokenKeys = listOf("GITHUB_TOKEN", "GH_TOKEN", "GH_TOKEN_CLASSIC")
val presentEnvTokens = envTokenKeys.filter { !providers.environmentVariable(it).orNull.isNullOrBlank() }
val firstEnvToken = envTokenKeys.firstNotNullOfOrNull { providers.environmentVariable(it).orNull?.takeIf(String::isNotBlank) }.orEmpty()

val nativeManifestFile = layout.buildDirectory.file("ffmpeg-native-manifest.properties")

abstract class DownloadReleaseNativeLibsTask : DefaultTask() {
    @get:Input
    abstract val releaseRepo: Property<String>

    @get:Input
    abstract val releaseVersion: Property<String>

    @get:Input
    abstract val bundle: Property<String>

    @get:Input
    abstract val license: Property<String>

    @get:Input
    abstract val small: Property<Boolean>

    @get:Input
    abstract val debugBuild: Property<Boolean>

    @get:Input
    abstract val targets: ListProperty<String>

    @get:Input
    abstract val linuxArch: Property<String>

    @get:Input
    abstract val windowsArch: Property<String>

    @get:Input
    abstract val macosArch: Property<String>

    @get:Input
    abstract val configHash: Property<String>

    @get:Input
    abstract val dryRun: Property<Boolean>

    @get:Internal
    abstract val githubToken: Property<String>

    @get:Internal
    abstract val projectDirPath: DirectoryProperty

    @get:Internal
    abstract val manifestFile: RegularFileProperty

    private fun downloadFile(url: String, dest: File, token: String) {
        dest.parentFile?.mkdirs()
        var currentUrl = url
        var redirects = 0
        while (redirects < 10) {
            val conn = URI(currentUrl).toURL().openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 30_000
            conn.readTimeout = 120_000
            conn.setRequestProperty("User-Agent", "FFmpeg-Kit_KMP-Gradle")
            if (token.isNotBlank() && currentUrl.startsWith("https://github.com/")) {
                conn.setRequestProperty("Authorization", "Bearer $token")
            }
            val code = conn.responseCode
            when (code) {
                HttpURLConnection.HTTP_MOVED_PERM,
                HttpURLConnection.HTTP_MOVED_TEMP,
                HttpURLConnection.HTTP_SEE_OTHER,
                307, 308 -> {
                    val loc = conn.getHeaderField("Location")
                        ?: throw GradleException("Redirect without Location header for $currentUrl")
                    conn.disconnect()
                    currentUrl = loc
                    redirects++
                }
                HttpURLConnection.HTTP_OK -> {
                    conn.inputStream.use { input ->
                        FileOutputStream(dest).use { output ->
                            input.copyTo(output)
                        }
                    }
                    conn.disconnect()
                    return
                }
                else -> {
                    val err = conn.errorStream?.bufferedReader()?.readText()?.take(300).orEmpty()
                    conn.disconnect()
                    throw GradleException("Failed to download $url (HTTP $code): $err")
                }
            }
        }
        throw GradleException("Too many redirects while downloading $url")
    }

    private fun extractZipMatching(zipFile: File, destDir: File, predicate: (String) -> Boolean): List<File> {
        val extracted = mutableListOf<File>()
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val normalized = entry.name.replace('\\', '/')
                if (!entry.isDirectory && predicate(normalized)) {
                    val outFile = File(destDir, File(normalized).name)
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                    extracted.add(outFile)
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return extracted
    }

    @TaskAction
    fun download() {
        val repo = releaseRepo.get()
        val version = releaseVersion.get()
        val b = bundle.get()
        val lic = license.get()
        val dbgSuffix = if (debugBuild.get()) "-debug" else ""
        val smSuffix = if (small.get()) "-small" else ""
        val targetList = targets.get()
        val rootDir = projectDirPath.get().asFile
        val token = githubToken.getOrElse("")
        val isDryRun = dryRun.get()
        val aarName = "bundle-${b}-shared${dbgSuffix}${smSuffix}-${lic}-release.aar"

        if (isDryRun) {
            println("=== FFmpeg-Kit_KMP GitHub Release Download Dry Run ===")
            println("sourceMode     = release (default: no custom compile parameters)")
            println("releaseRepo    = $repo")
            println("releaseVersion = $version")
            println("bundle         = $b")
            println("license        = $lic")
            println("small          = ${small.get()}")
            println("debugBuild     = ${debugBuild.get()}")
            println("targets        = ${targetList.joinToString(",")}")
            println("configHash     = ${configHash.get()}")
        }

        val tmpDir = File(rootDir, "build/tmp/ffmpeg-release-download").apply {
            if (!isDryRun) mkdirs()
        }

        targetList.forEach { target ->
            when (target) {
                "android" -> {
                    val url = "https://github.com/$repo/releases/download/$version-android/$aarName"
                    val dest = File(rootDir, "ffmpeg-aar-wrapper/libs/$aarName")
                    if (isDryRun) {
                        println("  [android] $url -> ${dest.absolutePath}")
                    } else {
                        println("==> Downloading Android AAR from GitHub Release: $url")
                        downloadFile(url, dest, token)
                        println("==> Staged ${dest.absolutePath} (${dest.length() / 1024} KiB)")
                    }
                }
                "windows" -> {
                    val arch = windowsArch.get()
                    val jnaDir = if (arch == "aarch64") "win32-aarch64" else "win32-x86-64"
                    val asset = "bundle-${b}-windows-${arch}-shared${dbgSuffix}${smSuffix}-${lic}.zip"
                    val url = "https://github.com/$repo/releases/download/$version-windows/$asset"
                    val dest = File(rootDir, "shared/src/jvmMain/resources/$jnaDir/ffmpegkit.dll")
                    if (isDryRun) {
                        println("  [windows] $url -> ${dest.absolutePath}")
                    } else {
                        println("==> Downloading Windows shared bundle from GitHub Release: $url")
                        val zipFile = File(tmpDir, asset)
                        downloadFile(url, zipFile, token)
                        val stageDir = File(tmpDir, "win-extract").apply { deleteRecursively(); mkdirs() }
                        val found = extractZipMatching(zipFile, stageDir) { name ->
                            val base = File(name).name.lowercase()
                            base == "ffmpegkit.dll" || base == "libffmpegkit.dll"
                        }
                        val dll = found.firstOrNull()
                            ?: throw GradleException("ffmpegkit.dll not found inside downloaded archive $asset")
                        dest.parentFile?.mkdirs()
                        dll.copyTo(dest, overwrite = true)
                        println("==> Staged ${dest.absolutePath} (${dest.length() / 1024} KiB)")
                    }
                }
                "linux" -> {
                    val arch = linuxArch.get()
                    val jnaDir = if (arch == "aarch64") "linux-aarch64" else "linux-x86-64"
                    val asset = "bundle-${b}-linux-${arch}-shared${dbgSuffix}${smSuffix}-${lic}.zip"
                    val url = "https://github.com/$repo/releases/download/$version-linux/$asset"
                    val destDir = File(rootDir, "shared/src/jvmMain/resources/$jnaDir")
                    if (isDryRun) {
                        println("  [linux]   $url -> ${destDir.absolutePath}")
                    } else {
                        println("==> Downloading Linux shared bundle from GitHub Release: $url")
                        val zipFile = File(tmpDir, asset)
                        downloadFile(url, zipFile, token)
                        destDir.deleteRecursively()
                        destDir.mkdirs()
                        val extracted = extractZipMatching(zipFile, destDir) { name ->
                            val base = File(name).name
                            base.endsWith(".so") || base.contains(".so.")
                        }
                        if (extracted.none { it.name == "libffmpegkit.so" }) {
                            throw GradleException("libffmpegkit.so not found inside downloaded archive $asset")
                        }
                        val manifest = File(destDir, "native-deps.txt")
                        manifest.writeText(extracted.map { it.name }.distinct().sorted().joinToString("\n") + "\n")
                        println("==> Staged ${extracted.size} Linux shared libs into ${destDir.absolutePath}")
                    }
                }
                "macos" -> {
                    val arch = macosArch.get()
                    val jnaDir = if (arch == "x86_64") "darwin-x86-64" else "darwin-aarch64"
                    val asset = "bundle-${b}-macos-universal${dbgSuffix}${smSuffix}-${lic}.xcframework.zip"
                    val url = "https://github.com/$repo/releases/download/$version-macos/$asset"
                    val dest = File(rootDir, "shared/src/jvmMain/resources/$jnaDir/libffmpegkit.dylib")
                    if (isDryRun) {
                        println("  [macos]   $url -> ${dest.absolutePath}")
                    } else {
                        println("==> Downloading macOS xcframework bundle from GitHub Release: $url")
                        val zipFile = File(tmpDir, asset)
                        downloadFile(url, zipFile, token)
                        val stageDir = File(tmpDir, "mac-extract").apply { deleteRecursively(); mkdirs() }
                        val found = extractZipMatching(zipFile, stageDir) { name ->
                            val lower = name.lowercase()
                            lower.endsWith("/libffmpegkit.dylib") ||
                                (lower.contains("macos") && lower.endsWith("ffmpegkit.framework/versions/a/ffmpegkit")) ||
                                (lower.contains("macos") && lower.endsWith("ffmpegkit.framework/ffmpegkit"))
                        }
                        val bin = found.maxByOrNull { it.length() }
                            ?: throw GradleException("macOS ffmpegkit binary not found inside downloaded archive $asset")
                        dest.parentFile?.mkdirs()
                        bin.copyTo(dest, overwrite = true)
                        println("==> Staged ${dest.absolutePath} (${dest.length() / 1024} KiB)")
                    }
                }
                else -> throw GradleException("Unknown release target '$target' (valid: linux, windows, macos, android)")
            }
        }

        if (!isDryRun) {
            val mf = manifestFile.get().asFile
            mf.parentFile?.mkdirs()
            mf.writeText(
                buildString {
                    appendLine("sourceMode=release")
                    appendLine("releaseRepo=$repo")
                    appendLine("releaseVersion=$version")
                    appendLine("configHash=${configHash.get()}")
                    appendLine("bundle=$b")
                    appendLine("license=$lic")
                    appendLine("small=${small.get()}")
                    appendLine("debugBuild=${debugBuild.get()}")
                    appendLine("buildFromSource=false")
                    appendLine("aarName=$aarName")
                    appendLine("targets=${targetList.joinToString(",")}")
                }
            )
            println("==> GitHub Release native artifacts staged successfully for targets: ${targetList.joinToString(",")}")
        }
    }
}

fun DownloadReleaseNativeLibsTask.configureReleaseDownload(
    config: ResolvedFfmpegConfig,
    targetsOverride: String = nativeTargetsValue,
    dryRunOverride: Boolean = ffmpegDryRunValue
) {
    val resolvedTargets = targetsOverride
        .ifBlank { "$hostNativeKey,android" }
        .split(',')
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .map { if (it == "host") hostNativeKey else it }
        .distinct()

    releaseRepo.set(ffmpegReleaseRepoValue)
    releaseVersion.set(ffmpegReleaseVersionValue)
    bundle.set(config.bundle)
    license.set(config.license)
    small.set(config.small)
    debugBuild.set(config.debugBuild)
    targets.set(resolvedTargets)
    linuxArch.set(config.linuxArch)
    windowsArch.set(config.windowsArch)
    macosArch.set(config.macosArch)
    configHash.set(config.configHash)
    dryRun.set(dryRunOverride)
    githubToken.set(firstEnvToken)
    projectDirPath.set(layout.projectDirectory)
    manifestFile.set(nativeManifestFile)
}

fun Exec.configureNativeBuildExec(
    config: ResolvedFfmpegConfig,
    targetsOverride: String = nativeTargetsValue,
    dryRunOverride: Boolean = ffmpegDryRunValue,
    useDocker: Boolean = nativeViaDockerValue
) {
    workingDir = repoDir
    val nativeEnv = config.toNativeEnv()
    val scriptArgs = buildList {
        val effectiveTargets = if (useDocker) targetsOverride.ifBlank { "linux,windows,android" } else targetsOverride
        if (effectiveTargets.isNotBlank()) add("--targets=$effectiveTargets")
        if (ffmpegDepsRepoValue.isNotBlank()) add("--deps-repo=$ffmpegDepsRepoValue")
        if (ffmpegKeepPrebuiltValue) add("--keep-prebuilt")
        if (ffmpegSkipToolchainSetupValue) add("--skip-toolchain-setup")
        if (dryRunOverride) add("--dry-run")
    }

    if (useDocker) {
        val cmd = mutableListOf(
            "docker", "run", "--rm",
            "--user", "root",
            "--entrypoint", "bash",
            "-v", "$repoAbsPathForDocker:/workspace",
            "-w", "/workspace"
        )
        presentEnvTokens.forEach { envKey ->
            cmd.addAll(listOf("-e", envKey))
        }
        nativeEnv.forEach { (k, v) ->
            if (v.isNotEmpty()) {
                cmd.addAll(listOf("-e", "$k=$v"))
            }
        }
        cmd.add(nativeDockerImageValue)
        cmd.add("/workspace/scripts/build-native.sh")
        cmd.addAll(scriptArgs)
        commandLine(cmd)
    } else {
        // Pass configuration explicitly via CLI flags as well as environment variables so that
        // WSL bash.exe on Windows (which drops non-WSLENV variables) still receives all settings.
        environment(nativeEnv)
        if (isWindowsHost && presentEnvTokens.isNotEmpty()) {
            val existingWslEnv = providers.environmentVariable("WSLENV").orNull.orEmpty()
            val merged = (existingWslEnv.split(':').filter { it.isNotBlank() } + presentEnvTokens)
                .distinct()
                .joinToString(":")
            environment("WSLENV", merged)
        }
        val cmd = mutableListOf(
            "bash", "scripts/build-native.sh",
            "--bundle=${config.bundle}",
            "--license=${config.license}",
            "--nonfree=${config.nonfree}",
            "--small=${config.small}",
            "--debug-build=${config.debugBuild}",
            "--build-from-source=${config.buildFromSource}",
            "--android-abis=${config.androidAbis.joinToString(",")}",
            "--linux-arch=${config.linuxArch}",
            "--windows-arch=${config.windowsArch}",
            "--macos-arch=${config.macosArch}",
            "--config-hash=${config.configHash}"
        )
        if (config.enableLibs.isNotEmpty()) {
            cmd.add("--enable-libs=${config.enableLibs.joinToString(",")}")
        }
        if (config.disableLibs.isNotEmpty()) {
            cmd.add("--disable-libs=${config.disableLibs.joinToString(",")}")
        }
        if (config.configureFlags.isNotEmpty()) {
            cmd.add("--ff-flags=${config.configureFlags}")
        }
        if (config.cflags.isNotEmpty()) cmd.add("--cflags=${config.cflags}")
        if (config.cxxflags.isNotEmpty()) cmd.add("--cxxflags=${config.cxxflags}")
        if (config.ffmpegVersion.isNotEmpty()) cmd.add("--ffmpeg-version=${config.ffmpegVersion}")
        if (config.ffmpegRepo.isNotEmpty()) cmd.add("--ffmpeg-repo=${config.ffmpegRepo}")
        if (config.ffmpegSourceDir.isNotEmpty()) cmd.add("--ffmpeg-source-dir=${config.ffmpegSourceDir}")
        cmd.addAll(scriptArgs)
        commandLine(cmd)
    }
}

abstract class VerifyNativeLibsTask : DefaultTask() {
    @get:Input
    abstract val requireAll: Property<Boolean>

    @get:Input
    abstract val requiredKeys: Property<String>

    @get:Input
    abstract val artifactPaths: MapProperty<String, String>

    @get:Input
    abstract val verifyFingerprint: Property<Boolean>

    @get:Input
    abstract val expectedConfigHash: Property<String>

    @get:Input
    abstract val sourceMode: Property<String>

    @get:Internal
    abstract val manifestFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val paths = artifactPaths.get()
        val keysToCheck = if (requireAll.get()) {
            paths.keys.toList()
        } else {
            requiredKeys.get().split(",").map { it.trim() }.filter { it.isNotEmpty() }
        }

        val missing = keysToCheck.mapNotNull { key ->
            val path = paths[key] ?: return@mapNotNull "$key -> <unconfigured>"
            val f = File(path)
            if (!f.isFile || f.length() == 0L) "$key -> $path" else null
        }

        if (missing.isNotEmpty()) {
            val modeHint = if (sourceMode.get() == "release") {
                "Download prebuilt GitHub Release binaries (default, no Docker needed)"
            } else {
                "Compile custom FFmpeg native libraries via Docker"
            }
            throw GradleException(
                buildString {
                    appendLine("Missing required native FFmpegKit artifact(s) (mode=${sourceMode.get()}, expected configHash=${expectedConfigHash.get()}):")
                    missing.forEach { appendLine("  - $it") }
                    appendLine()
                    appendLine("$modeHint:")
                    appendLine("  From host project : ./gradlew buildFfmpegNativeLibs")
                    appendLine("  From FFmpegKitKmp : ./gradlew buildNativeLibs")
                    appendLine("  Or pass -PbuildNative=true to prepare automatically before Gradle runs.")
                }
            )
        }

        if (verifyFingerprint.get()) {
            val manifest = manifestFile.orNull?.asFile
            if (manifest == null || !manifest.isFile) {
                throw GradleException(
                    "Native artifact fingerprint manifest not found at ${manifest?.absolutePath ?: "<unset>"}.\n" +
                        "Run buildFfmpegNativeLibs / buildNativeLibs (or pass -PbuildNative=true) to prepare matching FFmpeg binaries " +
                        "(mode=${sourceMode.get()}, expected configHash=${expectedConfigHash.get()}), or pass -PverifyNativeFingerprint=false to skip."
                )
            }
            val props = Properties().apply { manifest.inputStream().use { load(it) } }
            val actualHash = props.getProperty("configHash").orEmpty().trim()
            if (actualHash != expectedConfigHash.get()) {
                throw GradleException(
                    "Stale native FFmpegKit artifact detected!\n" +
                        "  Manifest configHash : ${actualHash.ifEmpty { "<empty>" }}\n" +
                        "  Expected configHash : ${expectedConfigHash.get()}\n" +
                        "Rebuild/re-download native artifacts with buildFfmpegNativeLibs / -PbuildNative=true."
                )
            }
        }
    }
}

// Explicit GitHub Release download task (usable regardless of active mode)
tasks.register<DownloadReleaseNativeLibsTask>("downloadReleaseNativeLibs") {
    group = "native"
    description = "Downloads prebuilt FFmpegKit native binaries directly from GitHub Release without Docker."
    configureReleaseDownload(activeConfig)
}

// Primary buildNativeLibs task:
//   - No custom compile params -> downloads from GitHub Release (default)
//   - Custom compile params    -> compiles FFmpeg via Docker
val buildNativeLibs = if (activeConfig.buildFromSource) {
    tasks.register<Exec>("buildNativeLibs") {
        group = "native"
        description = "Compiles custom FFmpeg and FFmpegKit native libraries via Docker using resolved Gradle/properties settings."
        configureNativeBuildExec(activeConfig)
    }
} else {
    tasks.register<DownloadReleaseNativeLibsTask>("buildNativeLibs") {
        group = "native"
        description = "Downloads prebuilt FFmpegKit native libraries from GitHub Release (default mode with no compile params)."
        configureReleaseDownload(activeConfig)
    }
}

tasks.register<Exec>("buildAudioOnlyNativeLibs") {
    group = "native"
    description = "Compiles the FFmpegKitKmp wrapper via Docker using the audio-only LGPL FFmpeg profile (strips video/network/hwaccels/devices)."
    val activeHash = activeConfig.configHash
    val targetHash = audioOnlyConfig.configHash
    doFirst {
        if (activeHash != targetHash) {
            logger.warn(
                "Current Gradle profile configHash ($activeHash) differs from audio-only configHash ($targetHash). " +
                    "Pass -PffmpegProfile=audio-only (or configure gradle/ffmpeg-kit.properties) when verifying/packaging."
            )
        }
    }
    configureNativeBuildExec(audioOnlyConfig)
}

if (activeConfig.buildFromSource) {
    tasks.register<Exec>("dryRunNativeBuild") {
        group = "native"
        description = "Dry-runs scripts/build-native.sh --dry-run (Docker source compile mode) without compiling."
        configureNativeBuildExec(activeConfig, dryRunOverride = true)
    }
    tasks.register<Exec>("buildAndroidNativeLib") {
        group = "native"
        description = "Compiles custom FFmpeg and FFmpegKit AAR for Android via Docker."
        configureNativeBuildExec(activeConfig, targetsOverride = "android")
    }
    tasks.register<Exec>("buildLinuxNativeLib") {
        group = "native"
        description = "Compiles custom FFmpeg and FFmpegKit shared library for Linux via Docker."
        configureNativeBuildExec(activeConfig, targetsOverride = "linux")
    }
    tasks.register<Exec>("buildWindowsNativeLib") {
        group = "native"
        description = "Compiles custom FFmpeg and FFmpegKit DLL for Windows via Docker (MinGW-w64)."
        configureNativeBuildExec(activeConfig, targetsOverride = "windows")
    }
    tasks.register<Exec>("buildMacosNativeLib") {
        group = "native"
        description = "Compiles custom FFmpeg and FFmpegKit dylib for macOS (requires macOS host)."
        configureNativeBuildExec(activeConfig, targetsOverride = "macos", useDocker = false)
    }
} else {
    tasks.register<DownloadReleaseNativeLibsTask>("dryRunNativeBuild") {
        group = "native"
        description = "Dry-runs GitHub Release download URLs (default mode with no compile params)."
        configureReleaseDownload(activeConfig, dryRunOverride = true)
    }
    tasks.register<DownloadReleaseNativeLibsTask>("buildAndroidNativeLib") {
        group = "native"
        description = "Downloads prebuilt Android FFmpegKit AAR from GitHub Release."
        configureReleaseDownload(activeConfig, targetsOverride = "android")
    }
    tasks.register<DownloadReleaseNativeLibsTask>("buildLinuxNativeLib") {
        group = "native"
        description = "Downloads prebuilt Linux FFmpegKit shared libraries from GitHub Release."
        configureReleaseDownload(activeConfig, targetsOverride = "linux")
    }
    tasks.register<DownloadReleaseNativeLibsTask>("buildWindowsNativeLib") {
        group = "native"
        description = "Downloads prebuilt Windows FFmpegKit DLL from GitHub Release."
        configureReleaseDownload(activeConfig, targetsOverride = "windows")
    }
    tasks.register<DownloadReleaseNativeLibsTask>("buildMacosNativeLib") {
        group = "native"
        description = "Downloads prebuilt macOS FFmpegKit library from GitHub Release."
        configureReleaseDownload(activeConfig, targetsOverride = "macos")
    }
}

// Auto-check tasks: if native artifact already exists (and matches configHash when fingerprint check is enabled),
// skip immediately; otherwise automatically build (Docker) or download (GitHub Release).
val manifestFileObj = nativeManifestFile.get().asFile
val expectedHashForEnsure = ffmpegConfigHash
val checkFingerprintForEnsure = verifyNativeFingerprintFlag

fun isNativeTargetReady(targetKey: String): Boolean {
    val path = nativeArtifactPaths[targetKey] ?: return false
    val artifact = File(path)
    if (!artifact.isFile || artifact.length() == 0L) return false
    if (!checkFingerprintForEnsure) return true
    if (!manifestFileObj.isFile) return false
    val props = Properties().apply { manifestFileObj.inputStream().use { load(it) } }
    return props.getProperty("configHash").orEmpty().trim() == expectedHashForEnsure
}

if (activeConfig.buildFromSource) {
    tasks.register<Exec>("ensureHostNativeLib") {
        group = "native"
        description = "Checks host JVM native FFmpegKit library; skips if ready & matching configHash, otherwise compiles via Docker."
        val target = hostNativeKey
        val artifactPath = nativeArtifactPaths.getValue(target)
        val manifest = manifestFileObj
        val expectedHash = expectedHashForEnsure
        val checkFp = checkFingerprintForEnsure
        onlyIf {
            val f = File(artifactPath)
            val ready = f.isFile && f.length() > 0L && (
                !checkFp || (
                    manifest.isFile &&
                        Properties().apply { manifest.inputStream().use { load(it) } }
                            .getProperty("configHash").orEmpty().trim() == expectedHash
                    )
                )
            !ready
        }
        configureNativeBuildExec(activeConfig, targetsOverride = target, useDocker = if (target == "macos") false else nativeViaDockerValue)
    }
    tasks.register<Exec>("ensureAndroidNativeLib") {
        group = "native"
        description = "Checks Android FFmpegKit AAR; skips if ready & matching configHash, otherwise compiles via Docker."
        val artifactPath = nativeArtifactPaths.getValue("android")
        val manifest = manifestFileObj
        val expectedHash = expectedHashForEnsure
        val checkFp = checkFingerprintForEnsure
        onlyIf {
            val f = File(artifactPath)
            val ready = f.isFile && f.length() > 0L && (
                !checkFp || (
                    manifest.isFile &&
                        Properties().apply { manifest.inputStream().use { load(it) } }
                            .getProperty("configHash").orEmpty().trim() == expectedHash
                    )
                )
            !ready
        }
        configureNativeBuildExec(activeConfig, targetsOverride = "android")
    }
} else {
    tasks.register<DownloadReleaseNativeLibsTask>("ensureHostNativeLib") {
        group = "native"
        description = "Checks host JVM native FFmpegKit library; skips if ready, otherwise downloads from GitHub Release."
        val target = hostNativeKey
        val artifactPath = nativeArtifactPaths.getValue(target)
        onlyIf {
            val f = File(artifactPath)
            !(f.isFile && f.length() > 0L)
        }
        configureReleaseDownload(activeConfig, targetsOverride = target)
    }
    tasks.register<DownloadReleaseNativeLibsTask>("ensureAndroidNativeLib") {
        group = "native"
        description = "Checks Android FFmpegKit AAR; skips if ready, otherwise downloads from GitHub Release."
        val artifactPath = nativeArtifactPaths.getValue("android")
        onlyIf {
            val f = File(artifactPath)
            !(f.isFile && f.length() > 0L)
        }
        configureReleaseDownload(activeConfig, targetsOverride = "android")
    }
}

tasks.register<Delete>("cleanNativeLibs") {
    group = "native"
    description = "Deletes staged FFmpegKit native libraries, AARs, and build/ffmpeg-native-manifest.properties."
    delete(
        layout.projectDirectory.dir("shared/src/jvmMain/resources/linux-x86-64"),
        layout.projectDirectory.dir("shared/src/jvmMain/resources/linux-aarch64"),
        layout.projectDirectory.dir("shared/src/jvmMain/resources/win32-x86-64"),
        layout.projectDirectory.dir("shared/src/jvmMain/resources/win32-aarch64"),
        layout.projectDirectory.dir("shared/src/jvmMain/resources/darwin-aarch64"),
        layout.projectDirectory.dir("shared/src/jvmMain/resources/darwin-x86-64"),
        layout.projectDirectory.dir("ffmpeg-aar-wrapper/libs"),
        nativeManifestFile
    )
}

tasks.register<VerifyNativeLibsTask>("verifyNativeLibs") {
    group = "native"
    description = "Verifies required JVM native FFmpegKit library (or all libraries when -PrequireAllNativeLibs=true)."
    requireAll.set(requireAllNativeFlag)
    requiredKeys.set(hostNativeKey)
    artifactPaths.set(nativeArtifactPaths)
    verifyFingerprint.set(verifyNativeFingerprintFlag)
    expectedConfigHash.set(ffmpegConfigHash)
    sourceMode.set(activeConfig.sourceMode)
    manifestFile.set(nativeManifestFile)
    mustRunAfter("ensureHostNativeLib")
    if (buildNativeFlag) {
        dependsOn(buildNativeLibs)
    }
}

tasks.register<VerifyNativeLibsTask>("verifyAndroidNativeLib") {
    group = "native"
    description = "Verifies the Android FFmpegKit AAR exists and matches the configured FFmpeg variant."
    requireAll.set(false)
    requiredKeys.set("android")
    artifactPaths.set(nativeArtifactPaths)
    verifyFingerprint.set(verifyNativeFingerprintFlag)
    expectedConfigHash.set(ffmpegConfigHash)
    sourceMode.set(activeConfig.sourceMode)
    manifestFile.set(nativeManifestFile)
    mustRunAfter("ensureAndroidNativeLib")
    if (buildNativeFlag) {
        dependsOn(buildNativeLibs)
    }
}

tasks.register<VerifyNativeLibsTask>("verifyAllNativeLibs") {
    group = "native"
    description = "Verifies all four platform FFmpegKit native artifacts (Linux, Windows, macOS, Android) exist."
    requireAll.set(true)
    requiredKeys.set("linux,windows,macos,android")
    artifactPaths.set(nativeArtifactPaths)
    verifyFingerprint.set(verifyNativeFingerprintFlag)
    expectedConfigHash.set(ffmpegConfigHash)
    sourceMode.set(activeConfig.sourceMode)
    manifestFile.set(nativeManifestFile)
    mustRunAfter("ensureHostNativeLib", "ensureAndroidNativeLib")
    if (buildNativeFlag) {
        dependsOn(buildNativeLibs)
    }
}

tasks.register("printFfmpegBuildConfig") {
    group = "native"
    description = "Prints resolved FFmpeg execution mode, compilation settings, configure flags, config hash, and artifact status."
    val cfg = activeConfig
    val summary = buildString {
        appendLine("=== FFmpeg-Kit_KMP Build Configuration ===")
        appendLine("executionMode      : ${if (cfg.buildFromSource) "docker-source-compile (custom params detected)" else "github-release-download (default, no compile params)"}")
        appendLine("configSource       : ${when {
            parentGradleConfig.isNotEmpty() -> "parent-gradle (settings.gradle.kts extra[\"ffmpegKitConfig\"])"
            resolvedConfigFile != null -> resolvedConfigFile.absolutePath
            else -> "<none>"
        }}")
        appendLine("profile            : ${cfg.profile.ifEmpty { "<default>" }}")
        appendLine("repoCommit         : $ffmpegSubmoduleCommit")
        appendLine("buildersCommit     : $ffmpegBuildersCommit")
        appendLine("releaseSource      : $ffmpegReleaseRepoValue @ $ffmpegReleaseVersionValue")
        appendLine("bundle             : ${cfg.bundle}")
        appendLine("license            : ${cfg.license} (nonfree=${cfg.nonfree})")
        appendLine("small              : ${cfg.small}")
        appendLine("debugBuild         : ${cfg.debugBuild}")
        appendLine("buildFromSource    : ${cfg.buildFromSource}")
        appendLine("aarName            : ${cfg.aarName}")
        appendLine("configHash         : ${cfg.configHash}")
        appendLine("--- Targets & Architectures ---")
        appendLine("nativeTargets      : ${nativeTargetsValue.ifBlank { "<default>" }}")
        appendLine("androidAbis        : ${cfg.androidAbis.joinToString(",")}")
        appendLine("desktopArchs       : linux=${cfg.linuxArch}, windows=${cfg.windowsArch}, macos=${cfg.macosArch}")
        appendLine("--- Build Runner Options ---")
        appendLine("viaDocker          : $nativeViaDockerValue")
        appendLine("dockerImage        : $nativeDockerImageValue")
        appendLine("depsRepo           : ${ffmpegDepsRepoValue.ifBlank { "<default>" }}")
        appendLine("keepPrebuilt       : $ffmpegKeepPrebuiltValue")
        appendLine("skipToolchainSetup : $ffmpegSkipToolchainSetupValue")
        appendLine("dryRun             : $ffmpegDryRunValue")
        if (cfg.cflags.isNotEmpty() || cfg.cxxflags.isNotEmpty() || cfg.ldflags.isNotEmpty() ||
            cfg.ffmpegVersion.isNotEmpty() || cfg.ffmpegRepo.isNotEmpty() || cfg.ffmpegSourceDir.isNotEmpty()
        ) {
            appendLine("--- Compiler & Source Overrides ---")
            if (cfg.cflags.isNotEmpty()) appendLine("cflags             : ${cfg.cflags}")
            if (cfg.cxxflags.isNotEmpty()) appendLine("cxxflags           : ${cfg.cxxflags}")
            if (cfg.ldflags.isNotEmpty()) appendLine("ldflags            : ${cfg.ldflags}")
            if (cfg.ffmpegVersion.isNotEmpty()) appendLine("ffmpegVersion      : ${cfg.ffmpegVersion}")
            if (cfg.ffmpegRepo.isNotEmpty()) appendLine("ffmpegRepo         : ${cfg.ffmpegRepo}")
            if (cfg.ffmpegSourceDir.isNotEmpty()) appendLine("ffmpegSourceDir    : ${cfg.ffmpegSourceDir}")
        }
        appendLine("--- External Libraries ---")
        appendLine("enableLibs         : ${cfg.enableLibs.joinToString(",").ifEmpty { "<none>" }}")
        appendLine("disableLibs        : ${cfg.disableLibs.joinToString(",").ifEmpty { "<none>" }}")
        appendLine("--- Component Selection ---")
        appendLine("strip              : everything=${cfg.disableEverything}, autodetect=${cfg.disableAutodetect}, network=${cfg.disableNetwork}, hwaccels=${cfg.disableHwaccels}, devices=${cfg.disableDevices}, programs=${cfg.disablePrograms}")
        appendLine("protocols (+)      : ${cfg.protocols.joinToString(",").ifEmpty { "<none>" }}")
        if (cfg.disableProtocols.isNotEmpty()) appendLine("protocols (-)      : ${cfg.disableProtocols.joinToString(",")}")
        appendLine("decoders (+)       : ${cfg.decoders.joinToString(",").ifEmpty { "<none>" }}")
        if (cfg.disableDecoders.isNotEmpty()) appendLine("decoders (-)       : ${cfg.disableDecoders.joinToString(",")}")
        appendLine("encoders (+)       : ${cfg.encoders.joinToString(",").ifEmpty { "<none>" }}")
        if (cfg.disableEncoders.isNotEmpty()) appendLine("encoders (-)       : ${cfg.disableEncoders.joinToString(",")}")
        appendLine("demuxers (+)       : ${cfg.demuxers.joinToString(",").ifEmpty { "<none>" }}")
        if (cfg.disableDemuxers.isNotEmpty()) appendLine("demuxers (-)       : ${cfg.disableDemuxers.joinToString(",")}")
        appendLine("muxers (+)         : ${cfg.muxers.joinToString(",").ifEmpty { "<none>" }}")
        if (cfg.disableMuxers.isNotEmpty()) appendLine("muxers (-)         : ${cfg.disableMuxers.joinToString(",")}")
        appendLine("parsers (+)        : ${cfg.parsers.joinToString(",").ifEmpty { "<none>" }}")
        if (cfg.disableParsers.isNotEmpty()) appendLine("parsers (-)        : ${cfg.disableParsers.joinToString(",")}")
        appendLine("bsfs (+)           : ${cfg.bsfs.joinToString(",").ifEmpty { "<none>" }}")
        if (cfg.disableBsfs.isNotEmpty()) appendLine("bsfs (-)           : ${cfg.disableBsfs.joinToString(",")}")
        appendLine("filters (+)        : ${cfg.filters.joinToString(",").ifEmpty { "<none>" }}")
        if (cfg.disableFilters.isNotEmpty()) appendLine("filters (-)        : ${cfg.disableFilters.joinToString(",")}")
        if (cfg.extraConfigureFlags.isNotEmpty()) {
            appendLine("extraFlags         : ${cfg.extraConfigureFlags.joinToString(" ")}")
        }
        cfg.platformOverrides.filterValues { !it.isEmpty() }.forEach { (p, ov) ->
            appendLine("override[$p]       : enable=${ov.enableLibs.joinToString(",")}, disable=${ov.disableLibs.joinToString(",")}, flags=${ov.extraConfigureFlags.joinToString(" ")}")
        }
        appendLine("configureFlags (${cfg.configureFlagsList.size}) :")
        cfg.configureFlagsList.forEach { appendLine("  $it") }
    }
    val pathsSnapshot = nativeArtifactPaths
    val manifestSnapshot = nativeManifestFile.get().asFile
    val expectedHashSnapshot = ffmpegConfigHash
    doLast {
        print(summary)
        println("--- Native Artifacts ---")
        pathsSnapshot.forEach { (k, p) ->
            val f = File(p)
            val status = if (f.isFile && f.length() > 0L) "OK (${f.length() / 1024} KiB)" else "MISSING"
            println("  $k : $status -> $p")
        }
        if (manifestSnapshot.isFile) {
            val mProps = Properties().apply { manifestSnapshot.inputStream().use { load(it) } }
            val actualHash = mProps.getProperty("configHash").orEmpty()
            val actualMode = mProps.getProperty("sourceMode").orEmpty()
            println("  manifest      : mode=${actualMode.ifEmpty { "<unknown>" }}, hash=$actualHash (matches=${actualHash == expectedHashSnapshot})")
        } else {
            println("  manifest      : <none>")
        }
    }
}
