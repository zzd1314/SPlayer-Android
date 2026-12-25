# FFmpeg 版本与裁剪后的组件清单。
# build.sh（Android 产物）和 host-test/run.sh（主机侧功能测试）共用这一份，
# 改动后请同步 README.md 的清单说明。

FFMPEG_VERSION="7.1.6"
FFMPEG_URL="https://ffmpeg.org/releases/ffmpeg-$FFMPEG_VERSION.tar.xz"
FFMPEG_SHA256="d1406dea139dba8b99409d78222272fe25fe30cc5dad7e11c70874f45e4ed17f"

# 解复用器（容器）。ape asf dsf iff tak wv tta mpc matroska aiff 是 Transcoder
# 走兜底解码的格式（DSDIFF 即 .dff 由 iff 解复用器处理）；其余是本地曲库里
# 常见、供听歌识曲解码的音频容器。
DEMUXERS="aac,ac3,aiff,amr,ape,asf,au,caf,dsf,dts,dtshd,eac3,flac,iff,matroska,mlp,mov,mp3,mpc,mpc8,ogg,shorten,tak,truehd,tta,w64,wav,wv"

# 解码器：无损（ape flac alac wavpack tak tta mpc7/8 wmalossless）、有损（aac mp3 opus vorbis
# wma 系列 ac3 eac3 dts）、DSD、语音，以及各种 PCM / WAV 里常见的 ADPCM。
# MP1/2/3 用浮点版：标准命令行默认选的就是浮点解码器（注册顺序靠前），与 ffmpeg-kit 时期的行为一致。
DECODERS="aac,aac_latm,ac3,eac3,alac,amrnb,amrwb,ape,dca,dsd_lsbf,dsd_lsbf_planar,dsd_msbf,dsd_msbf_planar,dst,flac,gsm,gsm_ms,mlp,mp1float,mp2float,mp3float,mp3adufloat,mp3on4float,mpc7,mpc8,opus,shorten,speex,tak,truehd,tta,vorbis,wavpack,wmalossless,wmapro,wmav1,wmav2,adpcm_g726,adpcm_g726le,adpcm_ima_qt,adpcm_ima_wav,adpcm_ms,pcm_alaw,pcm_f32be,pcm_f32le,pcm_f64be,pcm_f64le,pcm_mulaw,pcm_s16be,pcm_s16le,pcm_s24be,pcm_s24le,pcm_s32be,pcm_s32le,pcm_s8,pcm_u8,pcm_u16be,pcm_u16le,pcm_u24be,pcm_u24le,pcm_u32be,pcm_u32le"

# 码流解析器（按包类型选用，缺失时依赖解析器的解码器会出错）
PARSERS="aac,aac_latm,ac3,amr,dca,flac,mlp,mpegaudio,opus,tak,vorbis"
