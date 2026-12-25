#!/usr/bin/env bash
set -euo pipefail

# Re-exec under Homebrew GNU Bash 4+ on macOS (system /bin/bash is 3.2)
if (( BASH_VERSINFO[0] < 4 )); then
    for bash_bin in /opt/homebrew/bin/bash /usr/local/bin/bash; do
        if [[ -x "$bash_bin" ]]; then
            exec "$bash_bin" "$0" "$@"
        fi
    done
    echo "ERROR: GNU Bash 4+ is required (on macOS, install via: brew install bash)." >&2
    exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
BUILDER_DIR="${REPO_ROOT}/third_party/ffmpeg-kit-builders"

DEPS_REPO="${FFMPEG_KIT_DEPS_REPO:-akashskypatel/ffmpeg-kit-builders}"
BUNDLE="${FFMPEG_KIT_BUNDLE:-video_hw}"
LICENSE_MODE="${FFMPEG_KIT_LICENSE:-gpl}"
SMALL_BUILD="${FFMPEG_KIT_SMALL:-false}"
DEBUG_BUILD="${FFMPEG_KIT_DEBUG_BUILD:-false}"
NONFREE_BUILD="${FFMPEG_KIT_NONFREE:-false}"
BUILD_FROM_SOURCE="${FFMPEG_KIT_BUILD_FROM_SOURCE:-auto}"
ENABLE_LIBS="${FFMPEG_KIT_ENABLE_LIBS:-}"
DISABLE_LIBS="${FFMPEG_KIT_DISABLE_LIBS:-}"
FF_FLAGS="${FFMPEG_KIT_FF_FLAGS:-}"
EXTRA_CFLAGS="${FFMPEG_KIT_CFLAGS:-}"
EXTRA_CXXFLAGS="${FFMPEG_KIT_CXXFLAGS:-}"
FFMPEG_VERSION="${FFMPEG_KIT_FFMPEG_VERSION:-}"
FFMPEG_REPO="${FFMPEG_KIT_FFMPEG_REPO:-}"
FFMPEG_SOURCE_DIR="${FFMPEG_KIT_FFMPEG_SOURCE_DIR:-}"
ANDROID_ABIS="${FFMPEG_KIT_ANDROID_ABIS:-aarch64,armv7a,x86_64}"
LINUX_ARCH="${FFMPEG_KIT_LINUX_ARCH:-x86_64}"
WINDOWS_ARCH="${FFMPEG_KIT_WINDOWS_ARCH:-x86_64}"
MACOS_ARCH="${FFMPEG_KIT_MACOS_ARCH:-aarch64}"
CONFIG_HASH="${FFMPEG_KIT_CONFIG_HASH:-}"
TARGETS=""
KEEP_PREBUILT=false
SKIP_TOOLCHAIN_SETUP=false
DRY_RUN=false
HOST_OS="$(uname -s)"

usage() {
    cat <<'EOF'
Usage: scripts/build-native.sh [OPTIONS]

Compiles FFmpeg (optional custom source build) and FFmpegKit (C/C++ wrapper) from
third_party/ffmpeg-kit-builders, then stages the resulting native libraries into
the Gradle project directories:
  - linux   -> shared/src/jvmMain/resources/linux-x86-64/libffmpegkit.so (+ companion libs)
  - windows -> shared/src/jvmMain/resources/win32-x86-64/ffmpegkit.dll
  - macos   -> shared/src/jvmMain/resources/darwin-aarch64/libffmpegkit.dylib
  - android -> ffmpeg-aar-wrapper/libs/bundle-<bundle>-shared[-small]-<license>-release.aar

Options:
  --targets=LIST            Comma-separated targets: linux, windows, android, macos, host
                            Defaults to linux,windows,android on Linux and macos on macOS.
  --bundle=NAME             FFmpegKit bundle preset (default: video_hw; valid: base, audio, audio_ai, video, video_hw, video_ai_cpu, video_ai_gpu, video_hw_ai_cpu, video_hw_ai_gpu, full)
  --license=gpl|lgpl        License variant (default: gpl)
  --nonfree[=true|false]    Enable nonfree libraries such as libfdk-aac (default: false)
  --small[=true|false]      Enable --small size-optimized build (default: false)
  --debug-build[=true|false] Build FFmpeg and FFmpegKit with debug symbols and no stripping (default: false)
  --build-from-source       Compile FFmpeg C source locally instead of downloading prebuilt ffmpeg-*-static
  --prebuilt-ffmpeg         Force downloading upstream prebuilt ffmpeg-*-static archive
  --enable-libs=LIST        Comma-separated external libs to enable (passed as --enable-<lib>)
  --disable-libs=LIST       Comma-separated external libs to disable (passed as --disable-<lib>)
  --ff-flags=FLAGS          Space-separated FFmpeg ./configure flags (passed via single --ff-... arg)
  --cflags=FLAGS            Extra C compiler flags passed to runner.sh --cflags
  --cxxflags=FLAGS          Extra C++ compiler flags passed to runner.sh --cxxflags
  --ffmpeg-version=REF      FFmpeg git ref/tag to build (default: upstream n9.0.3)
  --ffmpeg-repo=URL         Custom FFmpeg git repository URL
  --ffmpeg-source-dir=PATH  Use an existing local FFmpeg source directory
  --android-abis=LIST       Comma-separated Android ABIs (default: aarch64,armv7a,x86_64; aliases: arm64-v8a,armeabi-v7a)
  --linux-arch=ARCH         Linux target arch (default: x86_64)
  --windows-arch=ARCH       Windows target arch (default: x86_64)
  --macos-arch=ARCH         macOS target arch (default: aarch64)
  --config-hash=HASH        Configuration fingerprint written to build/ffmpeg-native-manifest.properties
  --deps-repo=OWNER/REPO    GitHub repo hosting *-deps releases
                            (default: akashskypatel/ffmpeg-kit-builders)
  --keep-prebuilt           Do not delete intermediate prebuilt/<platform>-<arch> dirs
  --skip-toolchain-setup    Skip running upstream scripts/toolchain/setup-*.sh
  --dry-run                 Print resolved build configuration and runner commands without compiling
  -h, --help                Show this help
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --targets=*) TARGETS="${1#*=}"; shift ;;
        --targets) TARGETS="${2:-}"; shift 2 ;;
        --bundle=*) BUNDLE="${1#*=}"; shift ;;
        --license=*) LICENSE_MODE="${1#*=}"; shift ;;
        --nonfree) NONFREE_BUILD=true; shift ;;
        --nonfree=*) NONFREE_BUILD="${1#*=}"; shift ;;
        --small) SMALL_BUILD=true; shift ;;
        --small=*) SMALL_BUILD="${1#*=}"; shift ;;
        --debug-build) DEBUG_BUILD=true; shift ;;
        --debug-build=*) DEBUG_BUILD="${1#*=}"; shift ;;
        --build-from-source) BUILD_FROM_SOURCE=true; shift ;;
        --build-from-source=*) BUILD_FROM_SOURCE="${1#*=}"; shift ;;
        --prebuilt-ffmpeg) BUILD_FROM_SOURCE=false; shift ;;
        --enable-libs=*) ENABLE_LIBS="${1#*=}"; shift ;;
        --disable-libs=*) DISABLE_LIBS="${1#*=}"; shift ;;
        --ff-flags=*) FF_FLAGS="${1#*=}"; shift ;;
        --cflags=*) EXTRA_CFLAGS="${1#*=}"; shift ;;
        --cxxflags=*) EXTRA_CXXFLAGS="${1#*=}"; shift ;;
        --ffmpeg-version=*) FFMPEG_VERSION="${1#*=}"; shift ;;
        --ffmpeg-repo=*) FFMPEG_REPO="${1#*=}"; shift ;;
        --ffmpeg-source-dir=*) FFMPEG_SOURCE_DIR="${1#*=}"; shift ;;
        --android-abis=*) ANDROID_ABIS="${1#*=}"; shift ;;
        --linux-arch=*) LINUX_ARCH="${1#*=}"; shift ;;
        --windows-arch=*) WINDOWS_ARCH="${1#*=}"; shift ;;
        --macos-arch=*) MACOS_ARCH="${1#*=}"; shift ;;
        --config-hash=*) CONFIG_HASH="${1#*=}"; shift ;;
        --deps-repo=*) DEPS_REPO="${1#*=}"; shift ;;
        --keep-prebuilt) KEEP_PREBUILT=true; shift ;;
        --skip-toolchain-setup) SKIP_TOOLCHAIN_SETUP=true; shift ;;
        --dry-run) DRY_RUN=true; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "ERROR: Unknown argument: $1" >&2; usage; exit 1 ;;
    esac
done

normalize_bool() {
    case "${1,,}" in
        true|1|yes|y) echo "true" ;;
        false|0|no|n|"") echo "false" ;;
        *) echo "ERROR: Invalid boolean value '$1'." >&2; exit 1 ;;
    esac
}

SMALL_BUILD="$(normalize_bool "$SMALL_BUILD")"
DEBUG_BUILD="$(normalize_bool "$DEBUG_BUILD")"
NONFREE_BUILD="$(normalize_bool "$NONFREE_BUILD")"

normalize_android_arch() {
    case "${1,,}" in
        aarch64|arm64|arm64-v8a) echo "aarch64" ;;
        armv7a|arm|armeabi-v7a) echo "armv7a" ;;
        x86_64) echo "x86_64" ;;
        *) echo "ERROR: Unsupported Android ABI/arch '$1' (expected aarch64/arm64-v8a, armv7a/armeabi-v7a, x86_64)." >&2; exit 1 ;;
    esac
}

if [[ "${BUILD_FROM_SOURCE,,}" == "auto" ]]; then
    if [[ -n "$ENABLE_LIBS" || -n "$DISABLE_LIBS" || -n "$FF_FLAGS" || -n "$EXTRA_CFLAGS" || -n "$EXTRA_CXXFLAGS" || -n "$FFMPEG_VERSION" || -n "$FFMPEG_REPO" || -n "$FFMPEG_SOURCE_DIR" || "$DEBUG_BUILD" == "true" || "$NONFREE_BUILD" == "true" ]]; then
        BUILD_FROM_SOURCE="true"
    else
        BUILD_FROM_SOURCE="false"
    fi
else
    BUILD_FROM_SOURCE="$(normalize_bool "$BUILD_FROM_SOURCE")"
fi

if [[ ! -f "${BUILDER_DIR}/runner.sh" ]]; then
    echo "ERROR: Submodule third_party/ffmpeg-kit-builders is not initialized." >&2
    echo "Run: git submodule update --init --recursive" >&2
    exit 1
fi

if [[ -z "$TARGETS" ]]; then
    case "$HOST_OS" in
        Linux) TARGETS="linux,windows,android" ;;
        Darwin) TARGETS="macos" ;;
        *)
            echo "ERROR: Unsupported host OS '$HOST_OS'. Run on Linux (or Docker/WSL2) or macOS." >&2
            exit 1
            ;;
    esac
elif [[ "$TARGETS" == "host" ]]; then
    case "$HOST_OS" in
        Linux) TARGETS="linux" ;;
        Darwin) TARGETS="macos" ;;
        *)
            echo "ERROR: Unsupported host OS '$HOST_OS'." >&2
            exit 1
            ;;
    esac
fi

BASH_BIN="${HOMEBREW_BASH:-$(command -v bash)}"
BUNDLE_FLAG="${BUNDLE//_/-}"

LICENSE_ARGS=()
LICENSE_SUFFIX=""
if [[ "$LICENSE_MODE" == "gpl" ]]; then
    LICENSE_ARGS=(--gpl)
    LICENSE_SUFFIX="-gpl"
elif [[ "$LICENSE_MODE" != "lgpl" ]]; then
    echo "ERROR: Unsupported license '$LICENSE_MODE' (expected gpl or lgpl)." >&2
    exit 1
fi
if [[ "$NONFREE_BUILD" == "true" ]]; then
    LICENSE_ARGS+=(--enable-nonfree)
fi

SMALL_ARGS=()
SMALL_SUFFIX=""
AAR_SMALL_FLAG="--not-small"
if [[ "$SMALL_BUILD" == "true" ]]; then
    SMALL_ARGS=(--small)
    SMALL_SUFFIX="-small"
    AAR_SMALL_FLAG="--small"
fi

DEBUG_ARGS=()
DEBUG_SUFFIX=""
if [[ "$DEBUG_BUILD" == "true" ]]; then
    DEBUG_ARGS=(--debug-build)
    DEBUG_SUFFIX="-debug"
fi

COMPILER_AND_SRC_ARGS=()
if [[ -n "$EXTRA_CFLAGS" ]]; then
    COMPILER_AND_SRC_ARGS+=("--cflags=${EXTRA_CFLAGS}")
fi
if [[ -n "$EXTRA_CXXFLAGS" ]]; then
    COMPILER_AND_SRC_ARGS+=("--cxxflags=${EXTRA_CXXFLAGS}")
fi
if [[ -n "$FFMPEG_VERSION" ]]; then
    COMPILER_AND_SRC_ARGS+=("--ffmpeg-git-checkout-version=${FFMPEG_VERSION}")
fi
if [[ -n "$FFMPEG_REPO" ]]; then
    COMPILER_AND_SRC_ARGS+=("--ffmpeg-git-checkout=${FFMPEG_REPO}")
fi
if [[ -n "$FFMPEG_SOURCE_DIR" ]]; then
    COMPILER_AND_SRC_ARGS+=("--ffmpeg-source-dir=${FFMPEG_SOURCE_DIR}")
fi

build_lib_args_for_platform() {
    local platform_upper="${1^^}"
    local p_enable_var="FFMPEG_KIT_${platform_upper}_ENABLE_LIBS"
    local p_disable_var="FFMPEG_KIT_${platform_upper}_DISABLE_LIBS"
    local combined_enable="${ENABLE_LIBS}"
    local combined_disable="${DISABLE_LIBS}"
    if [[ -n "${!p_enable_var:-}" ]]; then
        combined_enable="${combined_enable:+${combined_enable},}${!p_enable_var}"
    fi
    if [[ -n "${!p_disable_var:-}" ]]; then
        combined_disable="${combined_disable:+${combined_disable},}${!p_disable_var}"
    fi

    PLATFORM_LIB_ARGS=()
    if [[ -n "$combined_enable" ]]; then
        IFS=',' read -ra _enable_arr <<< "$combined_enable"
        for _lib in "${_enable_arr[@]}"; do
            _lib="${_lib// /}"
            [[ -z "$_lib" ]] && continue
            PLATFORM_LIB_ARGS+=("--enable-${_lib}")
        done
    fi
    if [[ -n "$combined_disable" ]]; then
        IFS=',' read -ra _disable_arr <<< "$combined_disable"
        for _lib in "${_disable_arr[@]}"; do
            _lib="${_lib// /}"
            [[ -z "$_lib" ]] && continue
            PLATFORM_LIB_ARGS+=("--disable-${_lib}")
        done
    fi
}

# Upstream ffmpeg-kit-builders scripts/function.sh expands `$ff_flags_values` without `[*]`,
# so only element 0 of ff_flags_values reaches FFmpeg ./configure. Because do_configure()
# executes via `eval`, passing the entire configure flag string inside a SINGLE `--ff-...`
# argument safely delivers all flags without modifying the upstream submodule.
build_ff_flag_args_for_platform() {
    local platform_upper="${1^^}"
    local p_ff_var="FFMPEG_KIT_${platform_upper}_EXTRA_FF_FLAGS"
    local combined_ff="${FF_FLAGS}"
    if [[ -n "${!p_ff_var:-}" ]]; then
        combined_ff="${combined_ff:+${combined_ff} }${!p_ff_var}"
    fi

    PLATFORM_FF_FLAG_ARGS=()
    PLATFORM_FF_FLAGS_RAW="$combined_ff"
    if [[ -n "$combined_ff" ]]; then
        local _trimmed_ff
        _trimmed_ff="$(printf '%s' "$combined_ff" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//')"
        if [[ -n "$_trimmed_ff" ]]; then
            local _stripped_ff="${_trimmed_ff#--}"
            PLATFORM_FF_FLAG_ARGS=("--ff-${_stripped_ff}")
        fi
    fi
}

AAR_NAME="bundle-${BUNDLE}-shared${DEBUG_SUFFIX}${SMALL_SUFFIX}-${LICENSE_MODE}-release.aar"

if [[ "$DRY_RUN" == "true" ]]; then
    build_lib_args_for_platform "common"
    build_ff_flag_args_for_platform "common"
    echo "=== FFmpeg-Kit_KMP Native Build Dry Run ==="
    echo "targets          = ${TARGETS}"
    echo "bundle           = ${BUNDLE} (--${BUNDLE_FLAG}-bundle)"
    echo "license          = ${LICENSE_MODE} (nonfree=${NONFREE_BUILD})"
    echo "small            = ${SMALL_BUILD}"
    echo "debugBuild       = ${DEBUG_BUILD}"
    echo "buildFromSource  = ${BUILD_FROM_SOURCE}"
    echo "enableLibs       = ${ENABLE_LIBS:-<none>}"
    echo "disableLibs      = ${DISABLE_LIBS:-<none>}"
    echo "ffFlags          = ${FF_FLAGS:-<none>}"
    echo "cflags           = ${EXTRA_CFLAGS:-<none>}"
    echo "cxxflags         = ${EXTRA_CXXFLAGS:-<none>}"
    echo "ffmpegVersion    = ${FFMPEG_VERSION:-<upstream-default>}"
    echo "ffmpegRepo       = ${FFMPEG_REPO:-<upstream-default>}"
    echo "ffmpegSourceDir  = ${FFMPEG_SOURCE_DIR:-<none>}"
    echo "androidAbis      = ${ANDROID_ABIS}"
    echo "desktopArchs     = linux=${LINUX_ARCH}, windows=${WINDOWS_ARCH}, macos=${MACOS_ARCH}"
    echo "aarName          = ${AAR_NAME}"
    echo "configHash       = ${CONFIG_HASH:-<unset>}"
    echo "runner extraArgs = ${PLATFORM_LIB_ARGS[*]:-<none>}"
    echo "runner compArgs  = ${COMPILER_AND_SRC_ARGS[*]:-<none>}"
    echo "runner ffArg     = ${PLATFORM_FF_FLAG_ARGS[*]:-<none>}"
    exit 0
fi

# Resolve GitHub CLI authentication for downloading upstream *-deps release assets
if ! command -v gh >/dev/null 2>&1; then
    echo "ERROR: GitHub CLI (gh) is required to download upstream *-deps archives." >&2
    exit 1
fi

if [[ -z "${GITHUB_TOKEN:-}" && -z "${GH_TOKEN:-}" && -z "${GH_TOKEN_CLASSIC:-}" ]]; then
    if token="$(gh auth token 2>/dev/null)" && [[ -n "$token" ]]; then
        export GH_TOKEN="$token"
    else
        echo "ERROR: Set GITHUB_TOKEN or GH_TOKEN (or run 'gh auth login') so workflow-get-deps.sh can download upstream prebuilt deps from ${DEPS_REPO}." >&2
        exit 1
    fi
fi

# Ensure executable permissions on upstream scripts
chmod +x "${BUILDER_DIR}/runner.sh"
find "${BUILDER_DIR}/scripts" "${BUILDER_DIR}/FFmpegKit" -type f -name "*.sh" -exec chmod +x {} +

# Upstream scripts expect GITHUB_WORKSPACE to point to the builder root and
# GITHUB_REPOSITORY to point to the repo hosting the *-deps releases (also used
# by workflow-get-deps.sh to rewrite absolute .pc paths from upstream runners).
export GITHUB_WORKSPACE="${BUILDER_DIR}"
export GITHUB_REPOSITORY="${DEPS_REPO}"

run_privileged() {
    if [[ "$(id -u)" -eq 0 ]]; then
        env -u GITHUB_ENV "$@"
    else
        sudo -E env -u GITHUB_ENV "$@"
    fi
}

run_builder_script() {
    if [[ "$HOST_OS" == "Darwin" ]]; then
        run_privileged "$BASH_BIN" "$@"
    else
        run_privileged "$@"
    fi
}

declare -A TOOLCHAIN_READY=()

ensure_toolchain() {
    local platform="$1"
    [[ "$SKIP_TOOLCHAIN_SETUP" == "true" ]] && return 0
    [[ -n "${TOOLCHAIN_READY[$platform]:-}" ]] && return 0

    case "$HOST_OS:$platform" in
        Linux:windows)
            echo "==> Ensuring MinGW-w64 toolchain for Windows cross-compilation"
            run_builder_script "${BUILDER_DIR}/scripts/toolchain/setup-mingw-w64.sh"
            [[ -f /etc/profile.d/mingw-w64.sh ]] && source /etc/profile.d/mingw-w64.sh
            ;;
        Linux:android)
            echo "==> Ensuring Android SDK/NDK & Gradle toolchain"
            run_builder_script "${BUILDER_DIR}/scripts/toolchain/setup-android.sh"
            [[ -f /etc/profile.d/android-sdk.sh ]] && source /etc/profile.d/android-sdk.sh
            [[ -f /etc/profile.d/sdkman.sh ]] && source /etc/profile.d/sdkman.sh
            ;;
        Darwin:macos)
            if [[ -n "${CI:-}" ]]; then
                sudo xcodebuild -license accept || true
            fi
            ;;
    esac
    TOOLCHAIN_READY["$platform"]=1
}

prepare_and_build_kit() {
    local platform="$1"
    local arch="$2"
    local combo="${platform}-${arch}"

    echo "============================================================"
    echo "==> Building FFmpegKit (${BUNDLE}/${LICENSE_MODE}, small=${SMALL_BUILD}, fromSource=${BUILD_FROM_SOURCE}) for ${combo}"
    echo "============================================================"

    ensure_toolchain "$platform"

    pushd "${BUILDER_DIR}" >/dev/null

    # Isolate workflow-get-deps state per target
    export WORKFLOW_SEEN_STEPS=""
    export WORKFLOW_FORCE_SELF="false"
    rm -f "${BUILDER_DIR}/workflow-seen-steps.log"

    build_lib_args_for_platform "$platform"
    build_ff_flag_args_for_platform "$platform"

    local common_args=(
        --host="$platform"
        --arch="$arch"
        "${LICENSE_ARGS[@]}"
        "${SMALL_ARGS[@]}"
        "${DEBUG_ARGS[@]}"
        "--${BUNDLE_FLAG}-bundle"
        "${PLATFORM_LIB_ARGS[@]}"
        "${COMPILER_AND_SRC_ARGS[@]}"
        -y
        --no-bundle
        --skip
        --hide-banner
    )

    echo "==> Resolving dependency steps for ${combo}"
    local steps_output build_steps
    steps_output="$(run_builder_script ./runner.sh "${common_args[@]}" --dry-run --print-all-steps)"
    build_steps="$(printf '%s\n' "$steps_output" | awk -F= '/^WORKFLOW_BUILD_STEPS=/{print $2}' | tail -n 1)"

    if [[ -n "$build_steps" ]]; then
        local batch_dir
        batch_dir="$(mktemp -d "${RUNNER_TEMP:-/tmp}/ffmpeg-kit-deps-${combo}.XXXXXX")"
        export WORKFLOW_DEPENDENCY_DOWNLOAD_DIR="$batch_dir"

        echo "==> Downloading prebuilt dependency batch from ${DEPS_REPO} (${combo}-deps)"
        if ! run_builder_script ./scripts/workflow-get-deps.sh "$platform" "$arch" "$build_steps" --batch; then
            echo "WARNING: Batch dependency download failed for ${combo}; will try per-step download/build"
            rm -rf "$batch_dir"
            unset WORKFLOW_DEPENDENCY_DOWNLOAD_DIR
        fi

        local -a step_array=()
        read -ra step_array <<< "$build_steps"
        for step in "${step_array[@]}"; do
            if ! run_builder_script ./scripts/workflow-get-deps.sh "$platform" "$arch" "$step" --self; then
                echo "WARNING: Prebuilt archive missing for ${step} on ${combo}; compiling locally"
                run_builder_script ./runner.sh "${common_args[@]}" --build-only="$step"
            fi
        done

        if [[ -n "${WORKFLOW_DEPENDENCY_DOWNLOAD_DIR:-}" ]]; then
            rm -rf "$WORKFLOW_DEPENDENCY_DOWNLOAD_DIR"
            unset WORKFLOW_DEPENDENCY_DOWNLOAD_DIR
        fi
    fi

    if [[ "$BUILD_FROM_SOURCE" == "true" ]]; then
        echo "==> Compiling custom FFmpeg static library from source for ${combo}"
        if (( ${#PLATFORM_FF_FLAG_ARGS[@]} > 0 )); then
            echo "    FFmpeg configure flags: ${PLATFORM_FF_FLAGS_RAW}"
        fi
        run_builder_script ./runner.sh "${common_args[@]}" "${PLATFORM_FF_FLAG_ARGS[@]}" --ffmpeg=static -ff
    else
        local ffmpeg_artifact="ffmpeg-${BUNDLE}-${platform}-${arch}-static${DEBUG_SUFFIX}${SMALL_SUFFIX}${LICENSE_SUFFIX}"
        echo "==> Downloading prebuilt FFmpeg static archive (${ffmpeg_artifact})"
        run_builder_script ./scripts/workflow-get-deps.sh "$platform" "$arch" "$ffmpeg_artifact" --artifact-pattern
    fi

    echo "==> Compiling FFmpegKit C/C++ wrapper for ${combo}"
    run_builder_script ./runner.sh "${common_args[@]}" --kit=shared -fk

    popd >/dev/null
}

stage_desktop_artifact() {
    local platform="$1"
    local arch="$2"
    local dest_path="$3"
    shift 3
    local -a candidates=("$@")

    local kit_dir="${BUILDER_DIR}/prebuilt/${platform}-${arch}/ffmpeg-kit-${BUNDLE}-${platform}-${arch}-shared${DEBUG_SUFFIX}${SMALL_SUFFIX}${LICENSE_SUFFIX}"
    local src_file=""
    for rel in "${candidates[@]}"; do
        if [[ -f "${kit_dir}/${rel}" || -L "${kit_dir}/${rel}" ]]; then
            src_file="${kit_dir}/${rel}"
            break
        fi
    done

    if [[ -z "$src_file" ]]; then
        echo "ERROR: Built library not found under ${kit_dir} (checked: ${candidates[*]})" >&2
        ls -la "${kit_dir}" "${kit_dir}/lib" "${kit_dir}/bin" 2>/dev/null || true
        exit 1
    fi

    mkdir -p "$(dirname "$dest_path")"
    cp -Lv "$src_file" "$dest_path"
    chmod 644 "$dest_path"
    echo "==> Staged ${dest_path} ($(du -h "$dest_path" | cut -f1))"
}

cleanup_combo() {
    local combo="$1"
    if [[ "$KEEP_PREBUILT" != "true" ]]; then
        echo "==> Cleaning intermediate directory prebuilt/${combo}"
        run_privileged rm -rf "${BUILDER_DIR}/prebuilt/${combo}"
    fi
}

cleanup_combo_deps_only() {
    local platform="$1"
    local arch="$2"
    local combo="${platform}-${arch}"
    if [[ "$KEEP_PREBUILT" != "true" ]]; then
        echo "==> Cleaning intermediate deps/ffmpeg for prebuilt/${combo} (keeping compiled ffmpeg-kit)"
        run_privileged rm -rf \
            "${BUILDER_DIR}/prebuilt/${combo}/libraries" \
            "${BUILDER_DIR}/prebuilt/${combo}/ffmpeg-${BUNDLE}-${combo}-static${DEBUG_SUFFIX}${SMALL_SUFFIX}${LICENSE_SUFFIX}"
    fi
}

build_linux() {
    [[ "$HOST_OS" == "Linux" ]] || { echo "ERROR: linux target requires a Linux host." >&2; exit 1; }
    prepare_and_build_kit "linux" "$LINUX_ARCH"

    local kit_dir="${BUILDER_DIR}/prebuilt/linux-${LINUX_ARCH}/ffmpeg-kit-${BUNDLE}-linux-${LINUX_ARCH}-shared${DEBUG_SUFFIX}${SMALL_SUFFIX}${LICENSE_SUFFIX}"
    local jna_dir="linux-x86-64"
    [[ "$LINUX_ARCH" == "aarch64" ]] && jna_dir="linux-aarch64"
    local dest_dir="${REPO_ROOT}/shared/src/jvmMain/resources/${jna_dir}"

    if [[ ! -f "${kit_dir}/lib/libffmpegkit.so" && ! -L "${kit_dir}/lib/libffmpegkit.so" ]]; then
        echo "ERROR: Built library not found at ${kit_dir}/lib/libffmpegkit.so" >&2
        ls -la "${kit_dir}/lib" 2>/dev/null || true
        exit 1
    fi

    rm -rf "$dest_dir"
    mkdir -p "$dest_dir"

    while IFS= read -r -d '' so_file; do
        local base_name
        base_name="$(basename "$so_file")"
        cp -Lv "$so_file" "${dest_dir}/${base_name}"
        chmod 644 "${dest_dir}/${base_name}"
    done < <(find "${kit_dir}/lib" -maxdepth 1 \( -type f -o -type l \) -name "*.so" -print0 | sort -z)

    # Recursively bundle all non-core runtime shared libraries (e.g. libxcb-shape.so.0,
    # libsepol.so.1, libasound.so.2) from the manylinux builder so Linux JVM consumers
    # (including headless servers and newer Ubuntu/Debian) work with zero extra apt packages.
    local core_re='^(libc|libm|libmvec|libpthread|libdl|librt|libresolv|libutil|libnsl|libanl|libcrypt|libstdc\+\+|libgcc_s|ld-linux-x86-64|linux-vdso)\.so(\..+)?$'
    local added=1
    while (( added == 1 )); do
        added=0
        while IFS= read -r -d '' elf; do
            while IFS= read -r line; do
                local soname resolved
                if [[ "$line" =~ ^[[:space:]]*([^[:space:]]+)[[:space:]]*=\>[[:space:]]*(/[^[:space:]]+) ]]; then
                    soname="${BASH_REMATCH[1]}"
                    resolved="${BASH_REMATCH[2]}"
                    [[ "$soname" =~ $core_re ]] && continue
                    if [[ ! -f "${dest_dir}/${soname}" && -f "$resolved" ]]; then
                        cp -Lv "$resolved" "${dest_dir}/${soname}"
                        chmod 644 "${dest_dir}/${soname}"
                        patchelf --set-rpath '$ORIGIN:$ORIGIN/pulseaudio' "${dest_dir}/${soname}" 2>/dev/null || true
                        added=1
                    fi
                fi
            done < <(LD_LIBRARY_PATH="${dest_dir}" ldd "$elf" 2>/dev/null || true)
        done < <(find "$dest_dir" -maxdepth 1 -type f \( -name "*.so" -o -name "*.so.*" \) -print0)
    done

    local manifest="${dest_dir}/native-deps.txt"
    : > "$manifest"
    while IFS= read -r -d '' so_file; do
        printf '%s\n' "$(basename "$so_file")" >> "$manifest"
    done < <(find "$dest_dir" -maxdepth 1 -type f \( -name "*.so" -o -name "*.so.*" \) -print0 | sort -z)

    chmod 644 "$manifest"
    echo "==> Staged Linux native libraries into ${dest_dir}:"
    ls -lh "$dest_dir"
    echo "==> Verifying RPATH resolution (ldd without LD_LIBRARY_PATH):"
    ldd "${dest_dir}/libffmpegkit.so" || true
    cleanup_combo "linux-${LINUX_ARCH}"
}

build_windows() {
    [[ "$HOST_OS" == "Linux" ]] || { echo "ERROR: windows target requires a Linux host with MinGW-w64." >&2; exit 1; }
    prepare_and_build_kit "windows" "$WINDOWS_ARCH"
    local jna_dir="win32-x86-64"
    [[ "$WINDOWS_ARCH" == "aarch64" ]] && jna_dir="win32-aarch64"
    stage_desktop_artifact "windows" "$WINDOWS_ARCH" \
        "${REPO_ROOT}/shared/src/jvmMain/resources/${jna_dir}/ffmpegkit.dll" \
        "bin/ffmpegkit.dll" "bin/libffmpegkit.dll" "lib/ffmpegkit.dll" "lib/libffmpegkit.dll"
    cleanup_combo "windows-${WINDOWS_ARCH}"
}

build_macos() {
    [[ "$HOST_OS" == "Darwin" ]] || { echo "ERROR: macos target requires a macOS host." >&2; exit 1; }
    prepare_and_build_kit "macos" "$MACOS_ARCH"
    local jna_dir="darwin-aarch64"
    [[ "$MACOS_ARCH" == "x86_64" ]] && jna_dir="darwin-x86-64"
    stage_desktop_artifact "macos" "$MACOS_ARCH" \
        "${REPO_ROOT}/shared/src/jvmMain/resources/${jna_dir}/libffmpegkit.dylib" \
        "lib/libffmpegkit.dylib"
    cleanup_combo "macos-${MACOS_ARCH}"
}

build_android() {
    [[ "$HOST_OS" == "Linux" ]] || { echo "ERROR: android target requires a Linux host." >&2; exit 1; }
    local -a android_archs=()
    local -a aar_platforms=()
    IFS=',' read -ra _raw_abis <<< "$ANDROID_ABIS"
    for _abi in "${_raw_abis[@]}"; do
        _abi="${_abi// /}"
        [[ -z "$_abi" ]] && continue
        local _norm
        _norm="$(normalize_android_arch "$_abi")"
        android_archs+=("$_norm")
        aar_platforms+=("android-${_norm}")
    done
    if (( ${#android_archs[@]} == 0 )); then
        echo "ERROR: No valid Android ABIs specified in --android-abis='${ANDROID_ABIS}'." >&2
        exit 1
    fi

    for arch in "${android_archs[@]}"; do
        prepare_and_build_kit "android" "$arch"
        cleanup_combo_deps_only "android" "$arch"
    done

    local aar_platform_csv
    aar_platform_csv="$(IFS=','; echo "${aar_platforms[*]}")"
    echo "==> Packaging Android AAR (${AAR_NAME}) for platforms: ${aar_platform_csv}"
    pushd "${BUILDER_DIR}" >/dev/null
    run_builder_script "${BUILDER_DIR}/scripts/android/build_aar.sh" \
        --platform="${aar_platform_csv}" \
        --bundle="${BUNDLE}" \
        --license="${LICENSE_MODE}" \
        "${AAR_SMALL_FLAG}" \
        --create-aar \
        --reset \
        --local
    popd >/dev/null

    local src_aar="${BUILDER_DIR}/tools/android/build/outputs/aar/${AAR_NAME}"
    local dest_aar="${REPO_ROOT}/ffmpeg-aar-wrapper/libs/${AAR_NAME}"

    if [[ ! -f "$src_aar" ]]; then
        echo "ERROR: Expected AAR not found at ${src_aar}" >&2
        ls -la "${BUILDER_DIR}/tools/android/build/outputs/aar" 2>/dev/null || true
        exit 1
    fi

    mkdir -p "$(dirname "$dest_aar")"
    cp -v "$src_aar" "$dest_aar"
    chmod 644 "$dest_aar"
    echo "==> Staged ${dest_aar} ($(du -h "$dest_aar" | cut -f1))"

    if [[ "$KEEP_PREBUILT" != "true" ]]; then
        for arch in "${android_archs[@]}"; do
            cleanup_combo "android-${arch}"
        done
        run_privileged rm -rf "${BUILDER_DIR}/prebuilt/android"
    fi
}

IFS=',' read -ra TARGET_LIST <<< "$TARGETS"
for raw_target in "${TARGET_LIST[@]}"; do
    target="${raw_target// /}"
    [[ -z "$target" ]] && continue
    case "$target" in
        linux) build_linux ;;
        windows) build_windows ;;
        macos) build_macos ;;
        android) build_android ;;
        *)
            echo "ERROR: Unknown target '$target' (valid: linux, windows, macos, android, host)." >&2
            exit 1
            ;;
    esac
done

mkdir -p "${REPO_ROOT}/build"
cat > "${REPO_ROOT}/build/ffmpeg-native-manifest.properties" <<EOF
sourceMode=source
configHash=${CONFIG_HASH}
bundle=${BUNDLE}
license=${LICENSE_MODE}
nonfree=${NONFREE_BUILD}
small=${SMALL_BUILD}
debugBuild=${DEBUG_BUILD}
buildFromSource=${BUILD_FROM_SOURCE}
aarName=${AAR_NAME}
targets=${TARGETS}
androidAbis=${ANDROID_ABIS}
linuxArch=${LINUX_ARCH}
windowsArch=${WINDOWS_ARCH}
macosArch=${MACOS_ARCH}
enableLibs=${ENABLE_LIBS}
disableLibs=${DISABLE_LIBS}
ffFlags=${FF_FLAGS}
cflags=${EXTRA_CFLAGS}
cxxflags=${EXTRA_CXXFLAGS}
ffmpegVersion=${FFMPEG_VERSION}
EOF
chmod 644 "${REPO_ROOT}/build/ffmpeg-native-manifest.properties"

echo "==> Native FFmpegKit build finished successfully for targets: ${TARGETS}"
