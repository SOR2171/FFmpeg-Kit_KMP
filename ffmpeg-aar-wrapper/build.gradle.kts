import java.io.File

val ffmpegAarFile = rootProject.extra["ffmpegAarFile"] as File

configurations.maybeCreate("default")
artifacts.add("default", ffmpegAarFile) {
    builtBy(rootProject.tasks.named("verifyAndroidNativeLib"))
}
