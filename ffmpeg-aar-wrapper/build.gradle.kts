configurations.maybeCreate("default")
artifacts.add("default", file("libs/bundle-video_hw-shared-gpl-release.aar")) {
    builtBy(rootProject.tasks.named("verifyAndroidNativeLib"))
}