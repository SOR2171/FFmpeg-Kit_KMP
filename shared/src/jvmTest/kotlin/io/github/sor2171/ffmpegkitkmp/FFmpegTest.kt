package io.github.sor2171.ffmpegkitkmp

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FFmpegTest {

    private fun runCommand(vararg command: String): String {
        val output = FFmpegRunner.execute(*command)
        println("output = $output")
        assertNotNull(output)
        return output
    }

    @Test
    fun testFFmpegVersion() {
        println("OS: ${System.getProperty("os.name")}")
        println("Arch: ${System.getProperty("os.arch")}")

        runCommand("-version")
        runCommand("-encoders")
    }

    @Test
    fun testFFmpegCreateColorBar() {
        runCommand(
            "-f lavfi",
            "-i testsrc=duration=2:size=640x360:rate=30",
            "-f null -"
        )
    }

    @Test
    fun ffprobe() {
        val tempDir = Files.createTempDirectory("ffmpegkit-test-")
        val sampleFile = tempDir.resolve("test_测试_miku.mp4").toFile()
        try {
            val normalizedPath = sampleFile.absolutePath.replace('\\', '/')
            val pathArg = "\"$normalizedPath\""
            runCommand(
                "-y",
                "-f lavfi",
                "-i testsrc=duration=1:size=320x240:rate=25",
                "-c:v libx264",
                "-pix_fmt yuv420p",
                pathArg
            )
            assertTrue(sampleFile.exists() && sampleFile.length() > 0L, "Generated test video must exist")

            val result = FFmpegRunner.ffprobe(
                "-v quiet",
                "-print_format json",
                "-show_format",
                "-show_streams",
                pathArg
            )
            println(result)
            assertNotNull(result)
            assertTrue(result.contains("\"streams\""), "ffprobe output should contain streams JSON")
            assertTrue(result.contains("\"format\""), "ffprobe output should contain format JSON")
        } finally {
            sampleFile.delete()
            tempDir.toFile().deleteRecursively()
        }
    }
}