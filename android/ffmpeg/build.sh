#!/usr/bin/env bash
#
# 构建随包轻量 FFmpeg → libsplayer_audio.so（arm64-v8a）
#
# 依赖：Android NDK r27c + bash 环境（Linux / macOS / Windows 的 Git Bash、MSYS2）
#       不需要宿主 C 编译器（见下方 hostcc-probe-stub.sh 说明）
#
# 用法：bash android/ffmpeg/build.sh
#       OPTFLAGS=-Os bash android/ffmpeg/build.sh      # 更小但略慢
# 产物：android/app/src/main/jniLibs/arm64-v8a/libsplayer_audio.so
#
set -euo pipefail

FFMPEG_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$FFMPEG_DIR/../.." && pwd)"
OUT_SO="$REPO_ROOT/android/app/src/main/jniLibs/arm64-v8a/libsplayer_audio.so"

# FFmpeg 版本与组件清单（与 host-test/run.sh 共用）
source "$FFMPEG_DIR/components.sh"

NDK="${NDK:-$REPO_ROOT/.toolchain/sdk/ndk/27.2.12479018}"
API=26
TRIPLE="aarch64-linux-android$API"
OPTFLAGS="${OPTFLAGS:--O2}"

# 构建目录放在临时目录：Windows 上的原生 make 不认 MSYS 路径，中文路径还会触发编码问题
BUILD_ROOT="${BUILD_ROOT:-${TMPDIR:-/tmp}/splayer-ffmpeg-lite}"
SRC="$BUILD_ROOT/ffmpeg-$FFMPEG_VERSION"
BUILD="$BUILD_ROOT/build-arm64"

case "$(uname -s)" in
  Linux*)          HOST_TAG=linux-x86_64 ;;
  Darwin*)         HOST_TAG="$(basename "$(ls -d "$NDK"/toolchains/llvm/prebuilt/darwin-* | head -1)")" ;;
  MINGW*|MSYS*|CYGWIN*) HOST_TAG=windows-x86_64; IS_WINDOWS=1 ;;
  *) echo "不支持的构建环境: $(uname -s)" >&2; exit 1 ;;
esac
IS_WINDOWS="${IS_WINDOWS:-0}"
NDK="$(cd "$NDK" && pwd)"
TC="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
[ -d "$TC" ] || { echo "找不到 NDK 工具链: $TC（可用 NDK= 指定）" >&2; exit 1; }

# ---------------------------------------------------------------------------
# 1) FFmpeg 源码
# ---------------------------------------------------------------------------
if [ ! -f "$SRC/configure" ]; then
  mkdir -p "$BUILD_ROOT"
  echo "==> 下载 FFmpeg $FFMPEG_VERSION"
  curl -fsSL -o "$BUILD_ROOT/ffmpeg.tar.xz" "$FFMPEG_URL"
  actual="$(sha256sum "$BUILD_ROOT/ffmpeg.tar.xz" | cut -d' ' -f1)"
  if [ "$actual" != "$FFMPEG_SHA256" ]; then
    echo "FFmpeg 源码校验失败: $actual" >&2
    exit 1
  fi
  tar -xJf "$BUILD_ROOT/ffmpeg.tar.xz" -C "$BUILD_ROOT"
fi

# 宿主编译器探测桩（说明见脚本头部注释）
STUB="$BUILD_ROOT/hostcc-probe-stub.sh"
cp "$FFMPEG_DIR/hostcc-probe-stub.sh" "$STUB"
chmod +x "$STUB"

# ---------------------------------------------------------------------------
# 2) 工具链路径
# ---------------------------------------------------------------------------
FFMPEG_DIR_WIN="$FFMPEG_DIR"
if [ "$IS_WINDOWS" = 1 ]; then
  # NDK 自带的 make 是原生 Windows 程序，不认 MSYS 的 /c/... 路径，全部转成 C:/ 形式；
  # 编译器直接指定 clang.exe + --target，不经过 .cmd 包装脚本。
  NDK="$(cygpath -m "$NDK")"
  SRC="$(cygpath -m "$SRC")"
  BUILD="$(cygpath -m "$BUILD")"
  TC="$(cygpath -m "$TC")"
  STUB="$(cygpath -m "$STUB")"
  FFMPEG_DIR_WIN="$(cygpath -m "$FFMPEG_DIR")"
  OUT_SO="$(cygpath -m "$OUT_SO")"
  CC="$TC/bin/clang.exe --target=$TRIPLE"
fi
[ -n "${CC:-}" ] || CC="$TC/bin/$TRIPLE-clang"
MAKE="$NDK/prebuilt/$HOST_TAG/bin/make"
[ -x "$MAKE" ] || MAKE=make
JOBS="$(nproc 2>/dev/null || sysctl -n hw.ncpu)"

# ---------------------------------------------------------------------------
# 3) configure：关掉视频、滤镜、网络、命令行工具与全部外部库，只开上面的音频组件
# ---------------------------------------------------------------------------
mkdir -p "$BUILD"
cd "$BUILD"
echo "==> configure"
bash "$SRC/configure" \
  --target-os=android --arch=aarch64 --cpu=armv8-a \
  --enable-cross-compile \
  --sysroot="$TC/sysroot" \
  --cc="$CC" \
  --ar="$TC/bin/llvm-ar" --nm="$TC/bin/llvm-nm" --ranlib="$TC/bin/llvm-ranlib" \
  --strip="$TC/bin/llvm-strip" \
  --host-cc="$STUB" \
  --optflags="$OPTFLAGS" \
  --enable-static --disable-shared \
  --extra-cflags="-ffunction-sections -fdata-sections -fno-unwind-tables -fno-asynchronous-unwind-tables -fvisibility=hidden" \
  --disable-programs --disable-doc --disable-debug \
  --disable-avdevice --disable-avfilter --disable-swscale --disable-postproc --disable-network \
  --disable-autodetect \
  --disable-everything \
  --enable-protocol=file \
  --enable-demuxer="$DEMUXERS" \
  --enable-decoder="$DECODERS" \
  --enable-parser="$PARSERS"

if [ "$IS_WINDOWS" = 1 ]; then
  # configure 用 pwd 记录的是 MSYS 形式的源码路径（/tmp/... 或 /c/...），原生 make 读不到；
  # Makefile 和 config.h 里内联了这个路径，连同 config.mak 的 SRC_PATH 一起换成 C:/ 形式
  src_posix="$(sed -n 's|^SRC_PATH=||p' ffbuild/config.mak)"
  src_win="$(cygpath -m "$BUILD_ROOT/ffmpeg-$FFMPEG_VERSION")"
  sed -i "s|$src_posix|$src_win|g" Makefile config.h ffbuild/config.mak
fi

# ---------------------------------------------------------------------------
# 4) 编译静态库，再把 JNI 封装和它们链接成单个 .so
# ---------------------------------------------------------------------------
echo "==> make -j$JOBS"
# Windows 上并行编译偶发子进程启动失败（退出码 127），再跑一次即可；真正的编译错误会再次出现
"$MAKE" -j"$JOBS" || "$MAKE" -j"$JOBS"

echo "==> 链接 libsplayer_audio.so"
mkdir -p "$(dirname "$OUT_SO")"
"$TC/bin/clang" "--target=$TRIPLE" \
  -shared -O2 -fPIC -fvisibility=hidden -ffunction-sections -fdata-sections \
  -Wall -Wextra -Wno-unused-parameter \
  -I"$BUILD" -I"$SRC" -I"$FFMPEG_DIR_WIN" \
  "$FFMPEG_DIR_WIN/decoder.c" "$FFMPEG_DIR_WIN/jni.c" \
  "$BUILD/libavformat/libavformat.a" \
  "$BUILD/libavcodec/libavcodec.a" \
  "$BUILD/libswresample/libswresample.a" \
  "$BUILD/libavutil/libavutil.a" \
  -llog -lm \
  -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,--no-undefined \
  -Wl,-z,max-page-size=16384 -Wl,--build-id=none \
  -Wl,-soname,libsplayer_audio.so \
  -o "$OUT_SO"
"$TC/bin/llvm-strip" --strip-unneeded "$OUT_SO"

echo "==> 完成: $OUT_SO"
ls -l "$OUT_SO"
echo "    导出符号（应只有 JNI 入口）:"
"$TC/bin/llvm-nm" -D --defined-only "$OUT_SO" | awk '{print "      " $0}'
echo "    依赖的系统库:"
"$TC/bin/llvm-readelf" -d "$OUT_SO" | awk '/NEEDED/ {print "      " $0}'

echo "==> 校验格式覆盖"
bash "$FFMPEG_DIR/check-formats.sh" "$BUILD" \
  "$REPO_ROOT/android/app/src/main/java/top/imsyy/splayernext/playback/Transcoder.kt"
