package io.github.sor2171.ffmpegkitkmp

import com.sun.jna.Library
import com.sun.jna.Native
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING", "FunctionName")
actual interface FFmpegKitCLib : Library {
    actual companion object {
        private const val LINUX_RESOURCE_PREFIX = "/linux-x86-64"
        private const val LINUX_MAIN_LIB = "libffmpegkit.so"
        private const val LINUX_MANIFEST = "native-deps.txt"

        private fun resolveLibraryName(): String {
            val osName = System.getProperty("os.name").orEmpty().lowercase()
            val arch = System.getProperty("os.arch").orEmpty().lowercase()
            if (!osName.contains("linux") || (arch != "amd64" && arch != "x86_64")) {
                return "ffmpegkit"
            }

            val manifestStream = FFmpegKitCLib::class.java
                .getResourceAsStream("$LINUX_RESOURCE_PREFIX/$LINUX_MANIFEST")
                ?: return "ffmpegkit"

            val libNames = manifestStream.bufferedReader().use { reader ->
                reader.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .toList()
            }
            if (LINUX_MAIN_LIB !in libNames) {
                return "ffmpegkit"
            }

            val extractDir = Files.createTempDirectory("ffmpegkit-native-").toFile()
            Runtime.getRuntime().addShutdownHook(Thread {
                extractDir.deleteRecursively()
            })

            for (name in libNames) {
                val stream = FFmpegKitCLib::class.java
                    .getResourceAsStream("$LINUX_RESOURCE_PREFIX/$name")
                    ?: continue
                val target = File(extractDir, name)
                stream.use { input ->
                    Files.copy(input, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }

            val mainLib = File(extractDir, LINUX_MAIN_LIB)
            return if (mainLib.isFile) mainLib.absolutePath else "ffmpegkit"
        }

        actual val INSTANCE: FFmpegKitCLib by lazy {
            System.setProperty("jna.encoding", "UTF-8")
            Native.load(
                resolveLibraryName(),
                FFmpegKitCLib::class.java,
                mapOf(Library.OPTION_STRING_ENCODING to "UTF-8")
            )
        }
    }

    actual fun ffmpeg_kit_execute(command: String): Long
    actual fun ffmpeg_kit_session_get_state(sessionId: Long): Int
    actual fun ffmpeg_kit_session_get_logs_as_string(sessionId: Long): String?
    actual fun ffmpeg_kit_close_session(sessionId: Long)

    actual fun ffprobe_kit_execute(command: String): Long
    actual fun ffprobe_kit_close_session(sessionId: Long)
}