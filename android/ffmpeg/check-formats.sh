#!/usr/bin/env bash
#
# 校验裁剪后的 FFmpeg 仍覆盖应用依赖的音频格式。
#
# 手选组件清单最容易出的错是漏掉一项、某种格式就此悄悄解不了（例如 DSDIFF 在
# FFmpeg 里由 iff demuxer 负责，名字对不上很容易漏）。build.sh 的最后一步会调用
# 本脚本：任何一种格式对应的 demuxer / decoder 没有启用时以非零退出。
#
# 容器大多靠文件头探测，源码里没有可靠的扩展名表，所以映射关系在这里显式维护。
#
# 用法: check-formats.sh <构建目录> <Transcoder.kt>
set -euo pipefail

BUILD="$1"
TRANSCODER="$2"

# Transcoder.UNSUPPORTED：走兜底解码的扩展名，从代码里读，避免两边各写一份
fallback="$(awk '
  /UNSUPPORTED = setOf\(/ { on = 1 }
  on {
    while (match($0, /"[a-z0-9]+"/)) {
      printf "%s ", substr($0, RSTART + 1, RLENGTH - 2)
      $0 = substr($0, RSTART + RLENGTH)
    }
  }
  on && /\)/ { exit }
' "$TRANSCODER")"
[ -n "$fallback" ] || { echo "check-formats: 读不到 Transcoder.UNSUPPORTED" >&2; exit 1; }

# 听歌识曲会解码曲库里的任意文件，这些常见格式也要在
common="mp3 flac m4a mp4 aac ogg opus spx wav w64 au caf ac3 eac3 dts amr shn aifc"

# 扩展名=需要的 demuxer/需要的 decoder（逗号分隔）。
# mka 是通用容器，内容不限编解码器，这里列出常见的那几种。
covers() {
  cat <<'EOF'
ape=ape/ape
apl=ape/ape
wma=asf/wmav1,wmav2,wmapro,wmalossless
dsf=dsf/dsd_lsbf_planar,dsd_msbf_planar
dff=iff/dsd_lsbf,dsd_msbf,dst
tak=tak/tak
wv=wv/wavpack
tta=tta/tta
mka=matroska/aac,mp3float,flac,vorbis,opus,ac3,eac3,dca,mlp,truehd,wavpack,pcm_s16le
mpc=mpc,mpc8/mpc7,mpc8
aif=aiff/pcm_s16be,adpcm_ima_qt,adpcm_g726le
aiff=aiff/pcm_s16be,adpcm_ima_qt,adpcm_g726le
aifc=aiff/pcm_s16be,adpcm_ima_qt,adpcm_g726le
mp3=mp3/mp3float
flac=flac/flac
m4a=mov/aac,alac,mp3float
mp4=mov/aac,alac,mp3float
aac=aac/aac
ogg=ogg/vorbis,opus,flac,speex,mp3float
opus=ogg/opus
spx=ogg/speex
wav=wav/pcm_s16le,pcm_s24le,pcm_s32le,pcm_u8,pcm_f32le,pcm_f64le,pcm_alaw,pcm_mulaw,adpcm_ima_wav,adpcm_ms
w64=w64/pcm_s16le
au=au/pcm_mulaw,pcm_s8,pcm_s16be,pcm_alaw
caf=caf/pcm_s16le,alac,aac
ac3=ac3/ac3
eac3=eac3/eac3
dts=dts,dtshd/dca
amr=amr/amrnb
shn=shorten/shorten
EOF
}

need_demuxers=""
need_decoders=""
missing=""
for ext in $fallback $common; do
  entry="$(covers | grep -E "^$ext=" || true)"
  if [ -z "$entry" ]; then
    missing="$missing $ext(映射表里没有记录)"
    continue
  fi
  rest="${entry#*=}"
  demuxers="${rest%%/*}"
  decoders="${rest#*/}"
  for name in ${demuxers//,/ }; do need_demuxers="$need_demuxers $name"; done
  for name in ${decoders//,/ }; do need_decoders="$need_decoders $name"; done
done

# 已启用的组件名，空格分隔，便于下面用 case 做整词匹配
enabled_demuxers="$(sed -n 's/^#define CONFIG_\([A-Z0-9_]*\)_DEMUXER 1$/\1/p' "$BUILD/config_components.h" | tr 'A-Z\n' 'a-z ')"
enabled_decoders="$(sed -n 's/^#define CONFIG_\([A-Z0-9_]*\)_DECODER 1$/\1/p' "$BUILD/config_components.h" | tr 'A-Z\n' 'a-z ')"
[ -n "$enabled_demuxers" ] || { echo "check-formats: 读不到已启用的 demuxer: $BUILD/config_components.h" >&2; exit 1; }

for name in $(printf '%s\n' $need_demuxers | sort -u); do
  case " $enabled_demuxers" in *" $name "*) ;; *) missing="$missing (demuxer $name 未启用)" ;; esac
done
for name in $(printf '%s\n' $need_decoders | sort -u); do
  case " $enabled_decoders" in *" $name "*) ;; *) missing="$missing (decoder $name 未启用)" ;; esac
done

if [ -n "$missing" ]; then
  echo "check-formats: 以下格式没有被已启用的组件覆盖:$missing" >&2
  exit 1
fi
echo "check-formats: OK，$(echo $fallback $common | wc -w) 种扩展名对应的 $(printf '%s\n' $need_demuxers | sort -u | wc -l) 个 demuxer、$(printf '%s\n' $need_decoders | sort -u | wc -l) 个 decoder 均已启用"
