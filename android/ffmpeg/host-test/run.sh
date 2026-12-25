#!/usr/bin/env bash
#
# 解码核心的主机侧功能测试
#
# 用主机编译器按 components.sh 的同一份清单构建 FFmpeg，链接 decoder.c 编出命令行壳
# spaudio-test，对样本目录里的每个音频文件按应用里的两种用法（44.1kHz 立体声、
# 8kHz 单声道）各解码一次并独立校验输出。不需要连接 Android 设备。
#
# 用法: bash android/ffmpeg/host-test/run.sh <样本目录> [参考.wav]
#   样本目录里以 x- 开头的文件预期解码失败（用来测不支持的格式）；
#   文件名含 partial / cut 的是截断样本，只要求解出前半段；
#   含 nodur 的样本容器报告的时长不可靠（裸 AMR 按码率估算、Ogg Speex 的采样率口径不同），不比时长；
#   含 silent 的样本内容就是数字静音。
#   参考文件可选：样本若是同一段音频的各种无损格式，传入其原始 WAV 后会比对包络
#   （参考 ln_wav.wav 只与同前缀的 ln_*.xxx 样本比对）。
# 环境: CC=             主机 C 编译器，默认 gcc
#       LDFLAGS=        测试壳的附加链接参数
#       HOST_TEST_WORK= 工作目录，默认系统临时目录下 splayer-ffmpeg-lite/host
#       NDK=            没有 make 时借用 Android NDK 自带的 make（仅 Windows）
#       FFMPEG_REF=     可选，参考实现（标准 ffmpeg 命令行）的路径；给了就对每个样本
#                       逐样本比对，解码结果只允许舍入级别的差异
#
# 样本来源：https://samples.ffmpeg.org/ 与 https://fate-suite.ffmpeg.org/。
# APE / WMA / TAK / Musepack 等 FFmpeg 没有编码器的格式只能用现成样本；
# samples.ffmpeg.org/A-codecs/lossless/ 下有同一首歌 luckynight 的多种无损格式和 WAV。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
FFMPEG_DIR="$(cd "$HERE/.." && pwd)"
source "$FFMPEG_DIR/components.sh"

SAMPLES="${1:?用法: run.sh <样本目录> [参考.wav]}"
REF="${2:-}"
# 参考文件 ln_wav.wav 的适用前缀是 ln；同前缀的样本才与它比对
REF_STEM="${REF##*/}"
REF_STEM="${REF_STEM%%_*}"
FFMPEG_REF="${FFMPEG_REF:-}"
CC="${CC:-gcc}"
ROOT="${HOST_TEST_WORK:-${TMPDIR:-/tmp}/splayer-ffmpeg-lite}"
SRC="$ROOT/ffmpeg-$FFMPEG_VERSION"
BUILD="$ROOT/build-host"
EXE="$ROOT/spaudio-test"
[ -f "$SRC/configure" ] || {
  echo "找不到 FFmpeg 源码 $SRC（先运行一次 android/ffmpeg/build.sh 会自动下载）" >&2
  exit 1
}

# ---------------------------------------------------------------------------
# 工具：优先用 PATH 里的 make；Windows 上没有的话借用 NDK 自带的 make，它是原生
# Windows 程序，需要把路径换成 C:/ 形式并修正 configure 写进生成文件的源码路径。
# ---------------------------------------------------------------------------
MAKE=make
if ! command -v make >/dev/null 2>&1; then
  case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) ;;
    *) echo "找不到 make，请先安装" >&2; exit 1 ;;
  esac
  NDK="${NDK:?找不到 make：请安装 make，或用 NDK= 指定 Android NDK 以借用其自带的 make}"
  MAKE="$(cygpath -m "$NDK")/prebuilt/windows-x86_64/bin/make.exe"
  SRC="$(cygpath -m "$SRC")"
  BUILD="$(cygpath -m "$BUILD")"
  HERE="$(cygpath -m "$HERE")"
  FFMPEG_DIR="$(cygpath -m "$FFMPEG_DIR")"
  WINDOWS_MAKE=1
fi
JOBS="$(nproc 2>/dev/null || sysctl -n hw.ncpu)"

# ---------------------------------------------------------------------------
# 构建：主机版 FFmpeg（与 Android 版同一份组件清单）+ 测试壳
# ---------------------------------------------------------------------------
mkdir -p "$BUILD"
cd "$BUILD"
echo "==> configure（主机）"
bash "$SRC/configure" \
  --cc="$CC" --host-cc="$CC" \
  --optflags=-O2 \
  --enable-static --disable-shared \
  --disable-x86asm \
  --disable-programs --disable-doc --disable-debug \
  --disable-avdevice --disable-avfilter --disable-swscale --disable-postproc --disable-network \
  --disable-autodetect \
  --disable-everything \
  --enable-protocol=file \
  --enable-demuxer="$DEMUXERS" \
  --enable-decoder="$DECODERS" \
  --enable-parser="$PARSERS"

if [ "${WINDOWS_MAKE:-0}" = 1 ]; then
  src_posix="$(sed -n 's|^SRC_PATH=||p' ffbuild/config.mak)"
  src_win="$(cygpath -m "$ROOT/ffmpeg-$FFMPEG_VERSION")"
  sed -i "s|$src_posix|$src_win|g" Makefile config.h ffbuild/config.mak
fi

echo "==> make -j$JOBS"
"$MAKE" -j"$JOBS" || "$MAKE" -j"$JOBS"

echo "==> 链接测试壳"
# FFmpeg 各库在主机上可能依赖系统库（如 Windows 的 bcrypt），configure 记在
# EXTRALIBS-<lib> 里；LDFLAGS 留给链接器有问题的环境（例如 MinGW 的 GNU ld 崩溃时用
# LDFLAGS=-fuse-ld=lld）
EXTRALIBS="$(sed -n 's/^EXTRALIBS-\(avformat\|avcodec\|swresample\|avutil\)=//p' ffbuild/config.mak | tr '\n' ' ')"
# shellcheck disable=SC2086
"$CC" -O2 -Wall -I"$BUILD" -I"$SRC" -I"$FFMPEG_DIR" \
  "$HERE/main.c" "$FFMPEG_DIR/decoder.c" \
  "$BUILD/libavformat/libavformat.a" \
  "$BUILD/libavcodec/libavcodec.a" \
  "$BUILD/libswresample/libswresample.a" \
  "$BUILD/libavutil/libavutil.a" \
  $EXTRALIBS -lm ${LDFLAGS:-} \
  -o "$EXE"

# ---------------------------------------------------------------------------
# 运行
# ---------------------------------------------------------------------------
OUT="$ROOT/out"
rm -rf "$OUT"
mkdir -p "$OUT"
cd "$SAMPLES"

run_case() { # run_case <输入> <采样率> <声道> <参考.wav> → 退出码
  local stem="$OUT/$(basename "$1").$2x$3" ref_raw=""
  if [ -n "$FFMPEG_REF" ] && [ "$expect_fail" = 0 ]; then
    local layout=mono
    [ "$3" = 2 ] && layout=stereo
    ref_raw="$stem.ref.s16"
    # 参考实现同样经 swresample 完成降混和重采样（aresample 滤镜），输出裸 PCM；
    # 参考实现也解不了的文件不比
    "$FFMPEG_REF" -v error -nostdin -i "$1" -map 0:a:0 -af "aresample=$2:out_chlayout=$layout" \
      -f s16le -y "$ref_raw" >/dev/null 2>&1 || { rm -f "$ref_raw"; ref_raw=""; }
  fi
  "$EXE" "$1" "$stem.wav" "$2" "$3" "$4" "$ref_raw" 2>"$OUT/stderr.log"
}

pass=0
fail=0
for f in *; do
  [ -f "$f" ] || continue
  expect_fail=0
  case "$f" in x-*) expect_fail=1 ;; esac
  unset SPAUDIO_TEST_TRUNCATED SPAUDIO_TEST_NO_DURATION SPAUDIO_TEST_SILENT
  # 文件名含 partial / cut 的是被截断的样本：只要能解出前半段就算通过
  case "$f" in *partial*|*cut*) export SPAUDIO_TEST_TRUNCATED=1 ;; esac
  case "$f" in *nodur*) export SPAUDIO_TEST_NO_DURATION=1 ;; esac
  case "$f" in *silent*) export SPAUDIO_TEST_SILENT=1 ;; esac
  # 参考文件只与同前缀的样本比对：参考 ln_wav.wav 对应所有 ln_*.xxx
  use_ref=""
  if [ -n "$REF" ] && [ "${f%%_*}" = "${REF_STEM}" ]; then use_ref="$REF"; fi
  for spec in "44100 2" "8000 1"; do
    set +e
    line="$(run_case "$f" $spec "$use_ref")"
    rc=$?
    set -e
    if [ "$rc" -eq 2 ] && [ "$expect_fail" = 1 ]; then
      pass=$((pass + 1))
      echo "xfail  $line"
    elif [ "$rc" -eq 0 ]; then
      pass=$((pass + 1))
      echo "pass   $line"
    else
      fail=$((fail + 1))
      echo "FAIL   $line"
      sed 's/^/         /' "$OUT/stderr.log" | head -6
    fi
  done
done

# 错误路径：打不开的输入、非音频文件、空文件，都应失败且不留输出文件
printf 'this is not audio\n' >"$OUT/not-audio.bin"
: >"$OUT/empty.bin"
for bad in "$OUT/does-not-exist.bin" "$OUT/not-audio.bin" "$OUT/empty.bin"; do
  out="$OUT/$(basename "$bad").wav"
  set +e
  "$EXE" "$bad" "$out" 44100 2 >/dev/null 2>&1
  rc=$?
  set -e
  if [ "$rc" -eq 2 ] && [ ! -e "$out" ]; then
    pass=$((pass + 1))
    echo "xfail  $(basename "$bad")（rc=$rc，未留下输出文件）"
  else
    fail=$((fail + 1))
    state=已清理; [ -e "$out" ] && state=仍存在
    echo "FAIL   $(basename "$bad")：rc=$rc，输出文件$state"
  fi
done

echo
echo "通过 $pass，失败 $fail（输出 WAV 在 $OUT）"
[ "$fail" -eq 0 ]
