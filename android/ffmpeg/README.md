# 随包轻量 FFmpeg（libsplayer_audio.so）

兜底解码用的原生库：把 APE / WMA / DSD / TAK / WavPack / TTA / Musepack / AIFF /
MKA 等 Android 平台没有系统解码器的格式离线转成 PCM WAV，再交给 ExoPlayer 播放
（`playback/Transcoder.kt`）；听歌识曲也用它把任意曲目解码成 8 kHz 单声道指纹输入
（`service/RecognitionService.kt`）。

此前的 `com.arthenica:ffmpeg-kit-audio:6.0-2` 是通用命令行发行包：约 17 MB/ABI，
带了几百个用不到的视频解码器、编码器、滤镜，且 4 个 ABI 全量打包（合计 73.8 MB，
占 APK 的 85%）。本库只编入音频解码所需组件，静态链接成单个 `.so`，仅 arm64-v8a。

## 接口

- 产物：`android/app/src/main/jniLibs/arm64-v8a/libsplayer_audio.so`
- 入口：`playback/AudioDecoder.decode(input, output, sampleRate, channels)`
  输入任意受支持的音频文件，输出 16bit PCM WAV，等价于
  `ffmpeg -i 输入 -vn -acodec pcm_s16le -ar 采样率 -ac 声道数 输出.wav`。
  流式写盘，内存占用与曲目长度无关。返回 0 成功，负数为错误码（见 `decoder.h`）。
  失败时不留下输出文件。

## 源码

| 文件 | 内容 |
| --- | --- |
| `components.sh` | FFmpeg 版本与裁剪后的组件清单（Android 产物与主机测试共用） |
| `decoder.c` / `decoder.h` | 解码核心：解复用 → 解码 → 重采样 → 写 WAV。只依赖 FFmpeg，不依赖 JNI / Android |
| `jni.c` | JNI 入口，只做参数转换和字符串编码（`jstring` → 标准 UTF-8，文件名含 emoji 也不会出错） |
| `build.sh` | 下载源码 → configure → make → 链接成单个 `.so` → 校验 |
| `check-formats.sh` | 按「扩展名 → demuxer / decoder」映射表校验 `Transcoder` 依赖的格式都被已启用的组件覆盖，漏项时构建失败 |
| `host-test/` | 主机侧功能测试，不需要连接 Android 设备，见下文 |
| `hostcc-probe-stub.sh` | 见上文「构建」 |

## 主机侧功能测试

```bash
bash android/ffmpeg/host-test/run.sh <样本目录> [参考.wav]
```

用主机编译器（默认 `gcc`，Windows 上可用 MSYS2 的 mingw-w64 工具链）按 `components.sh`
的同一份清单构建主机版 FFmpeg，链接 `decoder.c` 编出命令行壳，对样本目录里的每个音频
文件按应用里的两种用法（44.1 kHz 立体声、8 kHz 单声道）各解码一次，并独立校验输出：
WAV 头与长度字段、时长与输入相符、非静音；给了参考 WAV 时还会比对包络。

装了标准 `ffmpeg` 的话，用 `FFMPEG_REF=/path/to/ffmpeg` 指定它的路径，测试壳会把参考实现
（同样经 `aresample` 降混和重采样）的输出与被测代码**逐样本比对**，只允许舍入级别的差异
（参考实现通常带 SIMD 优化，与纯 C 构建有 1~3 LSB 的出入）。这是最严格的一项检查，
改动组件清单后建议都带上它跑一遍。

样本的文件名约定：

| 文件名 | 含义 |
| --- | --- |
| `x-` 开头 | 预期解码失败（不支持的格式、加密文件），并确认失败时不留下输出文件 |
| 含 `partial` / `cut` | 被截断的样本，只要求解出前半段，不比时长 |
| 含 `nodur` | 容器报告的时长不可靠（裸 AMR 按码率估算、Ogg Speex 的采样率口径不同），不比时长 |
| 含 `silent` | 内容本身就是数字静音，不因「输出静音」判失败 |

样本可以从 <https://samples.ffmpeg.org/> 和 <https://fate-suite.ffmpeg.org/> 取。
APE / WMA / TAK / Musepack / DSD 等 FFmpeg 没有编码器的格式只能用现成样本；
`samples.ffmpeg.org/A-codecs/lossless/` 下有同一首歌（luckynight）的 APE / FLAC /
ALAC / TTA / Shorten 和原始 WAV，适合做交叉比对。

## 构建

```bash
bash android/ffmpeg/build.sh                 # -O2，默认
OPTFLAGS=-Os bash android/ffmpeg/build.sh    # 再省约 200 KB，解码速度略慢
```

实测（arm64-v8a，strip 后）：`-O2` 2.08 MB；`-Os` 再省约 200 KB，解码速度略慢。默认取 `-O2`：这个库做的是
整首曲目的离线转码（APE、DSD 都是计算密集型），200 KB 不值得换速度。LTO 实测无收益
（ThinLTO 反而更大），没有启用。

依赖只有 Android NDK r27c 和 bash 环境（Linux / macOS / Windows 的 Git Bash、MSYS2）。
NDK 默认取 `.toolchain/sdk/ndk/27.2.12479018`，可用 `NDK=` 指定；FFmpeg 源码由脚本
下载并校验 sha256，中间产物在系统临时目录 `splayer-ffmpeg-lite/` 下。

**不需要宿主 C 编译器。** FFmpeg 的 configure 会无条件探测一个 C11 宿主编译器，
但那只在构建期生成查表头文件（`--enable-hardcoded-tables`）时才真正用到；默认模式下
这些表由解码器在设备上初始化时计算，make 阶段不会编译或运行任何宿主程序。因此脚本
用 `hostcc-probe-stub.sh` 通过这道探测。如果以后改用 `--enable-hardcoded-tables`，
必须换成真实的宿主编译器。

Windows 上有两处额外处理（脚本已自动完成）：NDK 自带的 make 是原生 Windows 程序，
不认 MSYS 的 `/c/...` 路径，所有路径统一转成 `C:/` 形式；编译器直接指定
`clang.exe --target=...`，不经过 `.cmd` 包装脚本。

## 组件清单

清单以 `components.sh` 里的 `DEMUXERS` / `DECODERS` / `PARSERS` 为准，下面是选取思路。

| 类别 | 内容 |
| --- | --- |
| 解复用器 | `Transcoder` 走兜底解码的容器（ape asf dsf iff tak wv tta mpc matroska aiff），加上本地曲库常见的音频容器（mp3 flac ogg mov/mp4 wav w64 au caf aac ac3 eac3 dts amr mlp truehd shorten） |
| 无损解码器 | ape flac alac wavpack tak tta mpc7 mpc8 wmalossless shorten |
| 有损解码器 | aac aac_latm mp1float mp2float mp3float mp3adufloat mp3on4float opus vorbis speex wmav1 wmav2 wmapro ac3 eac3 dca mlp truehd amrnb amrwb gsm gsm_ms |
| DSD | dsd_lsbf dsd_msbf 及各自的 planar 变体、dst |
| PCM / ADPCM | 常见 pcm_* 位深与字节序组合，WAV / AIFF-C 里常见的 adpcm_ima_wav adpcm_ms adpcm_ima_qt adpcm_g726le |

MP1 / MP2 / MP3 只编浮点版解码器：标准命令行默认选的就是浮点版（注册顺序靠前），
与 ffmpeg-kit 时期的行为一致；定点版 `mp3` 的结果与之有 −60 dB 以下的差别。

两处容易漏的地方：`.dff`（DSDIFF）由 `iff` 解复用器负责，裸 `.eac3` 由独立的 `eac3`
解复用器负责，名字都对不上扩展名。`check-formats.sh` 就是为此存在的：它按「扩展名 →
demuxer / decoder」的映射表逐一核对，清单里漏掉任何一项都会让构建失败。

明确不编入：全部视频解码器、全部编码器、滤镜（avfilter）、设备采集（avdevice）、
swscale、postproc、网络协议、命令行工具（ffmpeg / ffprobe）、文档，以及全部外部库
（zlib / bz2 / lzma / iconv / openssl 等自动探测项）。

相对于原 ffmpeg-kit 的取舍：RealAudio（rm）、ATRAC（oma）、FLV 等与音乐曲库无关的
容器不再支持。这些格式此前也不会经 `Transcoder` 播放，只影响听歌识曲对这类文件的
匹配（该曲目会被跳过）。需要时往清单里加对应 demuxer + decoder 重新构建即可。

## 体积优化

- 函数 / 数据分段（`-ffunction-sections -fdata-sections`）+ 链接期裁剪
  （`--gc-sections`），未引用的代码不进最终 `.so`
- `--exclude-libs,ALL` 隐藏全部内部符号，只导出 JNI 入口
- 去掉 unwind 表；不编入外部库
- 链接参数 `-z,max-page-size=16384`，兼容 16 KB 页的设备

## 版本与校验

| 组件 | 版本 | 校验 |
| --- | --- | --- |
| FFmpeg 源码 | 7.1.6（7.1 LTS 分支的补丁版） | sha256 `d1406dea139dba8b99409d78222272fe25fe30cc5dad7e11c70874f45e4ed17f` |
| Android NDK | r27c（27.2.12479018） | Windows 包 sha1 `ac5f7762764b1f15341094e148ad4f847d050c38`（Google 官方仓库清单） |

## 许可

本库由 FFmpeg 源码构建，configure 输出的许可为 **LGPL-2.1-or-later**：未启用
`--enable-gpl`、`--enable-version3`、`--enable-nonfree`，也未链接任何外部库。
随应用分发时需遵守 LGPL 的要求，包括告知用户库的来源与版本、提供对应源码
（FFmpeg 源码见上表，本目录的 `components.sh`、`build.sh` 与 `decoder.c` / `jni.c` 即
完整的构建配方），以及保证用户可以用自行构建的兼容版本替换该 `.so`。
