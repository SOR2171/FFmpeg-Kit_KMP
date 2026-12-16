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
TARGETS=""
KEEP_PREBUILT=false
SKIP_TOOLCHAIN_SETUP=false
HOST_OS="$(uname -s)"

usage() {
    cat <<'EOF'
Usage: scripts/build-native.sh [OPTIONS]

Compiles FFmpegKit (C/C++ wrapper) from third_party/ffmpeg-kit-builders using
upstream prebuilt dependency & FFmpeg static archives, then stages the resulting
native libraries into the Gradle project directories:
  - linux   -> shared/src/jvmMain/resources/linux-x86-64/libffmpegkit.so
  - windows -> shared/src/jvmMain/resources/win32-x86-64/ffmpegkit.dll
  - macos   -> shared/src/jvmMain/resources/darwin-aarch64/libffmpegkit.dylib
  - android -> ffmpeg-aar-wrapper/libs/bundle-video_hw-shared-gpl-release.aar

Options:
  --targets=LIST          Comma-separated targets: linux, windows, android, macos, host
                          Defaults to linux,windows,android on Linux and macos on macOS.
  --bundle=NAME           FFmpegKit bundle preset (default: video_hw)
  --license=gpl|lgpl      License variant (default: gpl)
  --deps-repo=OWNER/REPO  GitHub repo hosting *-deps releases
                          (default: akashskypatel/ffmpeg-kit-builders)
  --keep-prebuilt         Do not delete intermediate prebuilt/<platform>-<arch> dirs
  --skip-toolchain-setup  Skip running upstream scripts/toolchain/setup-*.sh
  -h, --help              Show this help
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --targets=*) TARGETS="${1#*=}"; shift ;;
        --targets) TARGETS="${2:-}"; shift 2 ;;
        --bundle=*) BUNDLE="${1#*=}"; shift ;;
        --license=*) LICENSE_MODE="${1#*=}"; shift ;;
        --deps-repo=*) DEPS_REPO="${1#*=}"; shift ;;
        --keep-prebuilt) KEEP_PREBUILT=true; shift ;;
        --skip-toolchain-setup) SKIP_TOOLCHAIN_SETUP=true; shift ;;
        -h|--help) usage; exit 0 ;;
        *) echo "ERROR: Unknown argument: $1" >&2; usage; exit 1 ;;
    esac
done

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
    echo "==> Building FFmpegKit (${BUNDLE}/${LICENSE_MODE}) for ${combo}"
    echo "============================================================"

    ensure_toolchain "$platform"

    pushd "${BUILDER_DIR}" >/dev/null

    # Isolate workflow-get-deps state per target
    export WORKFLOW_SEEN_STEPS=""
    export WORKFLOW_FORCE_SELF="false"
    rm -f "${BUILDER_DIR}/workflow-seen-steps.log"

    local common_args=(
        --host="$platform"
        --arch="$arch"
        "${LICENSE_ARGS[@]}"
        "--${BUNDLE_FLAG}-bundle"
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

    local ffmpeg_artifact="ffmpeg-${BUNDLE}-${platform}-${arch}-static${LICENSE_SUFFIX}"
    echo "==> Downloading prebuilt FFmpeg static archive (${ffmpeg_artifact})"
    run_builder_script ./scripts/workflow-get-deps.sh "$platform" "$arch" "$ffmpeg_artifact" --artifact-pattern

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

    local kit_dir="${BUILDER_DIR}/prebuilt/${platform}-${arch}/ffmpeg-kit-${BUNDLE}-${platform}-${arch}-shared${LICENSE_SUFFIX}"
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
            "${BUILDER_DIR}/prebuilt/${combo}/ffmpeg-${BUNDLE}-${combo}-static${LICENSE_SUFFIX}"
    fi
}

build_linux() {
    [[ "$HOST_OS" == "Linux" ]] || { echo "ERROR: linux target requires a Linux host." >&2; exit 1; }
    prepare_and_build_kit "linux" "x86_64"

    local kit_dir="${BUILDER_DIR}/prebuilt/linux-x86_64/ffmpeg-kit-${BUNDLE}-linux-x86_64-shared${LICENSE_SUFFIX}"
    local dest_dir="${REPO_ROOT}/shared/src/jvmMain/resources/linux-x86-64"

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
    cleanup_combo "linux-x86_64"
}

build_windows() {
    [[ "$HOST_OS" == "Linux" ]] || { echo "ERROR: windows target requires a Linux host with MinGW-w64." >&2; exit 1; }
    prepare_and_build_kit "windows" "x86_64"
    stage_desktop_artifact "windows" "x86_64" \
        "${REPO_ROOT}/shared/src/jvmMain/resources/win32-x86-64/ffmpegkit.dll" \
        "bin/ffmpegkit.dll" "bin/libffmpegkit.dll" "lib/ffmpegkit.dll" "lib/libffmpegkit.dll"
    cleanup_combo "windows-x86_64"
}

build_macos() {
    [[ "$HOST_OS" == "Darwin" ]] || { echo "ERROR: macos target requires a macOS host." >&2; exit 1; }
    prepare_and_build_kit "macos" "aarch64"
    stage_desktop_artifact "macos" "aarch64" \
        "${REPO_ROOT}/shared/src/jvmMain/resources/darwin-aarch64/libffmpegkit.dylib" \
        "lib/libffmpegkit.dylib"
    cleanup_combo "macos-aarch64"
}

build_android() {
    [[ "$HOST_OS" == "Linux" ]] || { echo "ERROR: android target requires a Linux host." >&2; exit 1; }
    local -a android_archs=("aarch64" "armv7a" "x86_64")
    for arch in "${android_archs[@]}"; do
        prepare_and_build_kit "android" "$arch"
        cleanup_combo_deps_only "android" "$arch"
    done

    echo "==> Packaging Android AAR (bundle-${BUNDLE}-shared-${LICENSE_MODE}-release.aar)"
    pushd "${BUILDER_DIR}" >/dev/null
    run_builder_script "${BUILDER_DIR}/scripts/android/build_aar.sh" \
        --platform="android-aarch64,android-armv7a,android-x86_64" \
        --bundle="${BUNDLE}" \
        --license="${LICENSE_MODE}" \
        --not-small \
        --create-aar \
        --reset \
        --local
    popd >/dev/null

    local aar_name="bundle-${BUNDLE}-shared-${LICENSE_MODE}-release.aar"
    local src_aar="${BUILDER_DIR}/tools/android/build/outputs/aar/${aar_name}"
    local dest_aar="${REPO_ROOT}/ffmpeg-aar-wrapper/libs/${aar_name}"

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

echo "==> Native FFmpegKit build finished successfully for targets: ${TARGETS}"
