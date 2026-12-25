# FFmpeg Kit KMP

This is a Kotlin Multiplatform library project targeting Android, Desktop (JVM).

![Linux](https://img.shields.io/badge/Linux-FCC624?style=&logo=linux&logoColor=black)
![Win](https://img.shields.io/badge/Windows-10/11-2376bc?style=flat&logo=windows&logoColor=ffffff)
![macOS](https://img.shields.io/badge/MacOS-333?style=flat&logo=apple&logoColor=ffffff)
![Android](https://img.shields.io/badge/Android-3DDC84?style=flat&logo=android&logoColor=white)

![License](https://img.shields.io/badge/license-MIT%20%2B%20LGPL--3.0%20%2F%20GPL--3.0-blue)
![KMP](https://img.shields.io/badge/Kotlin_Multiplatform-7F52FF?style=flat&logo=kotlin&logoColor=white)

## About Supported Platforms

|         | X86 | X64 | Arm32 | Arm64 |
|---------|:---:|:---:|:-----:|:-----:|
| Android |     | ✅  |  ✅   |  ✅   |
| iOS     |     |     |       |       |
| Windows |     | ✅  |       |       |
| Linux   |     | ✅  |       |       |
| MacOS   |     |     |       |  ✅   |

I can't test the macOS and iOS version. Therefore, there is no iOS release.
PRs are welcome.

iOS support is planned, but not soon.

## Use with Gradle

> [!IMPORTANT]
> This version is subject to GPL-3.0,
> namely `bundle-video_hw-shared-gpl-release`.

```kotlin
commonMain.dependencies {
    implementation("io.github.sor2171:ffmpeg-kit-kmp:0.11.6")
}
```

## Build from Source

The native C/C++ wrapper ([akashskypatel/ffmpeg-kit-builders](https://github.com/akashskypatel/ffmpeg-kit-builders))
is included as a git submodule at [`third_party/ffmpeg-kit-builders`](./third_party/ffmpeg-kit-builders).
Prebuilt native binaries are no longer committed to Git; they are compiled before the Gradle build and staged into:

- [`shared/src/jvmMain/resources`](./shared/src/jvmMain/resources) (`linux-x86-64/libffmpegkit.so`, `win32-x86-64/ffmpegkit.dll`, `darwin-aarch64/libffmpegkit.dylib`)
- [`ffmpeg-aar-wrapper/libs`](./ffmpeg-aar-wrapper/libs) (`bundle-video_hw-shared-gpl-release.aar`)

1. Initialize the submodule:

```bash
git submodule update --init
```

2. Build native FFmpegKit libraries (requires `GH_TOKEN` or `GITHUB_TOKEN` to download upstream `*-deps` archives):

```bash
# Inspect resolved Gradle FFmpeg settings, configure flags, and configHash
./gradlew printFfmpegBuildConfig

# Dry-run scripts/build-native.sh with the resolved Gradle flags (no compilation)
./gradlew dryRunNativeBuild

# Build using the default upstream preset (video_hw + gpl)
./gradlew buildNativeLibs

# Build the audio-only LGPL wrapper (strips video/network/hwaccels/devices)
./gradlew buildAudioOnlyNativeLibs -PffmpegProfile=audio-only

# Build a single target platform
./gradlew buildAndroidNativeLib -PffmpegProfile=audio-only
./gradlew buildWindowsNativeLib -PffmpegProfile=audio-only
./gradlew buildLinuxNativeLib   -PffmpegProfile=audio-only
./gradlew buildMacosNativeLib   -PffmpegProfile=audio-only # macOS host only

# Clean staged native artifacts and manifest
./gradlew cleanNativeLibs

# Or directly via shell script
./scripts/build-native.sh --targets=linux,windows,android
./scripts/build-native.sh --targets=macos
```

### Execution Mode (Release Download vs Docker Source Compile)

- **Default (no custom compile parameters)**: `buildNativeLibs` / `build*NativeLib` directly downloads prebuilt binaries from GitHub Release (`akashskypatel/ffmpeg-kit-builders`) over HTTPS — **no Docker or native toolchain required**.
- **With any custom compile parameters** (e.g. `ffmpegProfile=audio-only`, `ffmpegDecoders=...`, `ffmpegEnableLibs=...`, `ffmpegCflags=...`, `ffmpegAndroidAbis=...`, `gradle/ffmpeg-kit.properties`, or `-PffmpegBuildFromSource=true`): Gradle automatically launches **Docker** (`nativeBuildViaDocker=true` by default on Windows/Linux; override with `-PnativeBuildViaDocker=false`) to compile custom FFmpeg & FFmpegKit from source.

### Detailed Gradle FFmpeg Configuration

Configuration precedence (highest to lowest):

1. Gradle CLI properties (`-PffmpegBundle=...` or `-Pffmpeg.bundle=...`)
2. Explicit properties file (`-PffmpegConfigFile=/path/to/ffmpeg-kit.properties`)
3. Auto-discovered host config when loaded via `includeBuild`: `<hostRoot>/gradle/ffmpeg-kit.properties`
4. Built-in profile preset (`-PffmpegProfile=audio-only` | `audio-minimal` | `default`)
5. Upstream default preset (`video_hw` + `gpl`, downloaded from GitHub Release)

Supported properties (camelCase with `-Pffmpeg*`, or dotted `ffmpeg.*` in properties files):

| Property | Description |
| --- | --- |
| `profile` | Built-in preset: `default`, `audio-only` (`base` + `lgpl` + audio libs/codecs), `audio-minimal` (`base` + `lgpl` + `--small`, native codecs only) |
| `bundle` | FFmpegKit bundle (`base`, `audio`, `audio_ai`, `video`, `video_hw`, `video_ai_cpu`, `video_ai_gpu`, `video_hw_ai_cpu`, `video_hw_ai_gpu`, `full`) |
| `license`, `nonfree` | `lgpl` or `gpl`; `nonfree=true` enables nonfree libraries (e.g. `libfdk-aac`) |
| `small`, `debugBuild` | Enable `--small` size optimization or `--debug-build` symbols/unstripped build (`true`/`false`) |
| `buildFromSource` | `auto` (default: GitHub Release download when no custom params; Docker compile when any custom param is set), `true`, or `false` |
| `releaseRepo`, `releaseVersion` | GitHub Release source for default prebuilt downloads (default: `akashskypatel/ffmpeg-kit-builders` @ submodule changelog version) |
| `disableEverything`, `disableAutodetect`, `disableNetwork`, `disableHwaccels`, `disableDevices`, `disablePrograms` | Strip toggles mapped to FFmpeg `--disable-*` flags |
| `enableLibs`, `disableLibs` | Comma-separated external libraries passed to `ffmpeg-kit-builders` (autodetected system libs in `disableLibs` are also forwarded as `--disable-<lib>` to FFmpeg `./configure`) |
| `protocols`, `decoders`, `encoders`, `demuxers`, `muxers`, `parsers`, `bsfs`, `filters` | Comma-separated whitelists (`--enable-<type>=...`) |
| `disableProtocols`, `disableDecoders`, `disableEncoders`, `disableDemuxers`, `disableMuxers`, `disableParsers`, `disableBsfs`, `disableFilters` | Comma-separated blacklists (`--disable-<type>=...`) |
| `extraConfigureFlags` | Shell-quoted extra flags appended to FFmpeg `./configure` (supports quoted values like `--extra-cflags="-O3 -ffast-math"`) |
| `cflags`, `cxxflags`, `ldflags` | Custom compiler/linker flags (`--cflags`, `--cxxflags`, `--extra-ldflags`) |
| `version`, `repo`, `sourceDir` | Custom FFmpeg git ref/tag, git repo URL, or local source directory |
| `androidAbis`, `linuxArch`, `windowsArch`, `macosArch` | Target ABI/arch selection (e.g. `androidAbis=arm64-v8a` or `aarch64,armv7a,x86_64`) |
| `<platform>.enableLibs`, `<platform>.disableLibs`, `<platform>.extraConfigureFlags` | Per-platform overrides for `android`, `windows`, `linux`, or `macos` |
| `nativeTargets` | Comma-separated targets (`linux,windows,android`, `macos`, `host`) |
| `nativeBuildViaDocker` | Run `build-native.sh` inside Docker when compiling from source (defaults to `true` on Windows/Linux) |
| `nativeDockerImage` | Override builder Docker image |
| `depsRepo`, `keepPrebuilt`, `skipToolchainSetup`, `dryRun` | Pass-through flags for `scripts/build-native.sh` |

3. Test and assemble with Gradle (pass `-PbuildNative=true` to compile native libraries automatically beforehand):

```bash
./gradlew :shared:jvmTest
./gradlew :shared:assemble
```

The built artifacts will be in [`shared/build/libs`](./shared/build/libs) /
[`shared/build/outputs/aar`](./shared/build/outputs/aar).

## Use in Kotlin

To run an FFmpeg command:

```kotlin
fun testFFmpegCreateColorBar() {
    val output = FFmpegRunner.execute(
        "-re",
        "-f lavfi",
        "-i testsrc=duration=10:size=1920x1080:rate=60",
        "-f null -"
    )
    println(output)
}
```

To run an FFprobe command:

```kotlin
fun ffprobe() {
    val json = FFmpegRunner.ffprobe(
        "-v quiet",
        "-print_format json",
        "-show_format",
        "-show_streams",
        "/path/to/your/video"
    )
    println(json)
}
```

## License & Compliance

The Kotlin code in this repository is MIT licensed (see [`LICENSE`](./LICENSE)).

This project uses FFmpeg Kit from
[akashskypatel/ffmpeg-kit-builders](https://github.com/akashskypatel/ffmpeg-kit-builders)
(submodule `third_party/ffmpeg-kit-builders`, v0.11.3). The upstream project is generally licensed under
[LGPL-3.0](https://github.com/akashskypatel/ffmpeg-kit-builders/blob/master/LICENSE),
but the Maven artifact `io.github.sor2171:ffmpeg-kit-kmp:xx.xx.xx` bundles
`bundle-video_hw-shared-gpl-release`, so that artifact is subject to GPL-3.0.

FFmpeg / FFmpeg Kit components may be subject to LGPL-3.0 or GPL-3.0 depending
on the build variant. Full texts are in [`LICENSE-LGPL`](./LICENSE-LGPL) and
[`LICENSE-GPL`](./LICENSE-GPL).

Whether you use the Maven artifact or build a JAR/AAR from this repository,
you must comply with the applicable LGPL/GPL terms when distributing. The MIT
license only applies to the Kotlin code in this repository and does not replace
your own compliance obligations for the bundled FFmpeg components.