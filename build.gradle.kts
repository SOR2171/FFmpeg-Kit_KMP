import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.Exec
import java.io.File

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

abstract class VerifyNativeLibsTask : DefaultTask() {
    @get:Input
    abstract val requireAll: Property<Boolean>

    @get:Input
    abstract val requiredKeys: Property<String>

    @get:Input
    abstract val artifactPaths: MapProperty<String, String>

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
            throw GradleException(
                buildString {
                    appendLine("Missing required native FFmpegKit artifact(s):")
                    missing.forEach { appendLine("  - $it") }
                    appendLine()
                    appendLine("Build native libraries from third_party/ffmpeg-kit-builders first:")
                    appendLine("  Linux / macOS: ./scripts/build-native.sh   (or ./gradlew buildNativeLibs)")
                    appendLine("  Windows (Docker): ./gradlew buildNativeLibs -PnativeTargets=linux,windows,android")
                    appendLine("  Or pass -PbuildNative=true to compile before Gradle runs.")
                }
            )
        }
    }
}

val nativeArtifactPaths = mapOf(
    "linux" to layout.projectDirectory.file("shared/src/jvmMain/resources/linux-x86-64/libffmpegkit.so").asFile.absolutePath,
    "windows" to layout.projectDirectory.file("shared/src/jvmMain/resources/win32-x86-64/ffmpegkit.dll").asFile.absolutePath,
    "macos" to layout.projectDirectory.file("shared/src/jvmMain/resources/darwin-aarch64/libffmpegkit.dylib").asFile.absolutePath,
    "android" to layout.projectDirectory.file("ffmpeg-aar-wrapper/libs/bundle-video_hw-shared-gpl-release.aar").asFile.absolutePath
)

val hostOsName = System.getProperty("os.name").lowercase()
val isWindowsHost = hostOsName.contains("win")
val hostNativeKey = when {
    hostOsName.contains("mac") || hostOsName.contains("darwin") -> "macos"
    isWindowsHost -> "windows"
    else -> "linux"
}

val buildNativeFlag = providers.gradleProperty("buildNative")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)

val requireAllNativeFlag = providers.gradleProperty("requireAllNativeLibs")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)

val nativeTargetsProp = providers.gradleProperty("nativeTargets").orElse("")
val nativeViaDockerProp = providers.gradleProperty("nativeBuildViaDocker")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(isWindowsHost)
val nativeDockerImageProp = providers.gradleProperty("nativeDockerImage")
    .orElse("ghcr.io/sor2171/ffmpeg-kit-builders-dev:latest")

val buildNativeLibs = tasks.register<Exec>("buildNativeLibs") {
    group = "native"
    description = "Compiles FFmpegKit native libraries from third_party/ffmpeg-kit-builders before Gradle builds."
    workingDir = layout.projectDirectory.asFile

    val useDocker = nativeViaDockerProp.get()
    val targets = nativeTargetsProp.get()
    val dockerImage = nativeDockerImageProp.get()
    val repoAbsPath = layout.projectDirectory.asFile.absolutePath

    if (useDocker) {
        val dockerTargets = targets.ifBlank { "linux,windows,android" }
        val cmd = mutableListOf(
            "docker", "run", "--rm",
            "--user", "root",
            "--entrypoint", "bash",
            "-v", "$repoAbsPath:/workspace",
            "-w", "/workspace"
        )
        listOf("GITHUB_TOKEN", "GH_TOKEN", "GH_TOKEN_CLASSIC").forEach { envKey ->
            if (!providers.environmentVariable(envKey).orNull.isNullOrBlank()) {
                cmd.addAll(listOf("-e", envKey))
            }
        }
        cmd.addAll(
            listOf(
                dockerImage,
                "/workspace/scripts/build-native.sh",
                "--targets=$dockerTargets"
            )
        )
        commandLine(cmd)
    } else {
        val cmd = mutableListOf("bash", "scripts/build-native.sh")
        if (targets.isNotBlank()) {
            cmd.add("--targets=$targets")
        }
        commandLine(cmd)
    }
}

tasks.register<VerifyNativeLibsTask>("verifyNativeLibs") {
    group = "native"
    description = "Verifies required JVM native FFmpegKit library (or all libraries when -PrequireAllNativeLibs=true)."
    requireAll.set(requireAllNativeFlag)
    requiredKeys.set(hostNativeKey)
    artifactPaths.set(nativeArtifactPaths)
    if (buildNativeFlag.get()) {
        dependsOn(buildNativeLibs)
    }
}

tasks.register<VerifyNativeLibsTask>("verifyAndroidNativeLib") {
    group = "native"
    description = "Verifies the compiled Android FFmpegKit AAR exists."
    requireAll.set(false)
    requiredKeys.set("android")
    artifactPaths.set(nativeArtifactPaths)
    if (buildNativeFlag.get()) {
        dependsOn(buildNativeLibs)
    }
}

tasks.register<VerifyNativeLibsTask>("verifyAllNativeLibs") {
    group = "native"
    description = "Verifies all four platform FFmpegKit native artifacts (Linux, Windows, macOS, Android) exist."
    requireAll.set(true)
    requiredKeys.set("linux,windows,macos,android")
    artifactPaths.set(nativeArtifactPaths)
    if (buildNativeFlag.get()) {
        dependsOn(buildNativeLibs)
    }
}