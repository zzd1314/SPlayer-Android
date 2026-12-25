# SPlayer-Next · Android 移植

把 [SPlayer-Next](https://github.com/SPlayer-Dev/SPlayer-Next)（Electron + Vue3 桌面音乐播放器）搬到 Android：**界面与交互使用原项目渲染层原样运行**，系统能力用 Kotlin 重写为主进程等价实现。

不是仿制、不是重绘：页面里跑的就是原项目的 Vue 组件、设计 token、动效与多语言资源。

## 目录

```
splayer-android/
├─ web/                     原项目渲染层（可独立构建）
│  ├─ src/                  415 个原文件（169 个 .vue / 213 个 .ts）
│  ├─ shared/               与主进程共享的类型与默认配置
│  ├─ src/platform/         安卓桥接：bridge / android-api / plugin-runtime / mock / boot
│  └─ dist/                 构建产物（已生成，并已打包进 APK assets）
├─ android/                 Android 工程
│  ├─ ffmpeg/               随包裁剪版 FFmpeg：组件清单、JNI 封装、构建脚本、主机侧测试
│  └─ app/src/main/
│     ├─ assets/web/        上面的 dist 产物
│     ├─ assets/defaults/   桌面端默认配置
│     ├─ jniLibs/arm64-v8a/ libsplayer_audio.so（预编译，约 2.1 MB）
│     └─ java/top/imsyy/splayernext/
│        ├─ bridge/         JsBridge + BridgeRouter（225 个通道）
│        ├─ playback/       Media3 播放器、DSP 均衡器/FFT、前台服务、FFmpeg 兜底解码
│        ├─ library/        MediaStore + SAF 扫描、标签与封面
│        ├─ data/           Room 数据库、配置、歌单、统计、下载、缓存
│        ├─ streaming/      Subsonic / Navidrome / Jellyfin / Emby
│        ├─ lyrics/         网易云 / QQ / 酷狗 / 本地歌词
│        ├─ api/            在线平台接口
│        ├─ service/        Last.fm、应用更新、插件仓库、外部 API/MCP 服务
│        └─ net/ util/      HTTP（Cookie 持久化）、JSON 工具
├─ examples/
│  └─ plugin-demo.js        可直接导入的 LX 兼容插件示例
├─ docs/
│  ├─ 01-原项目分析.md       原项目架构、模块、225 个通道清单式梳理
│  └─ 02-安卓移植方案.md     方案、模块映射、差异说明、构建步骤
├─ defaults-system-config.json  从原项目导出的默认配置
└─ _upstream/               原仓库快照（只读参考，可删除）
```

## 直接安装

从 [Releases](https://github.com/zzd1314/SPlayer-Android/releases/latest) 下载 `SPlayerNext-1.4.1-android.apk`（约 15 MB，minSdk 26 / Android 8.0+，仅 arm64-v8a）。1.4.0 及更早的版本约 87 MB，且额外包含 x86 / armeabi-v7a。仓库内不提交 APK，构建产物仍会输出到本地 `dist/`。

```bash
adb install -r SPlayerNext-1.4.1-android.apk
```

x86_64 模拟器（MuMu 等）依靠系统自带的 ARM 指令转译运行，原生 x86 / x86_64 设备无法安装。

首次启动按提示授予「音乐和音频」权限；应用会自动扫一遍 MediaStore，也可以到「设置 → 本地曲库」添加 SAF 目录。

## 快速构建

已用 JDK 21 + Android SDK 35 实际编译通过（`assembleDebug` 成功，产物内含 331 个渲染层资源）。

前置：JDK 17+、Android SDK Platform 35、Build-Tools 35。原生解码库已预编译在 `jniLibs/` 里，构建 APK **不需要 NDK**；只有调整 `android/ffmpeg/` 下的解码组件时才需要 NDK r27c 重新构建，方法见 [`android/ffmpeg/README.md`](android/ffmpeg/README.md)。

```bash
cd android
echo "sdk.dir=/path/to/Android/Sdk" > local.properties
./gradlew assembleDebug
# app/build/outputs/apk/debug/app-debug.apk
```

或直接用 Android Studio 打开 `android/` 目录。Gradle 与 Maven 仓库已配置国内镜像（腾讯云 / 阿里云）。

只改界面时单独构建渲染层：

```bash
cd web
npm install
npm run build          # 产出 dist/
# 再把 dist/* 覆盖到 android/app/src/main/assets/web/
```

### 可视化 UI 调节器

调节器不是静态画板，而是直接加载真实应用，因此选中的就是实际按钮、卡片和播放器组件。

```bash
cd web
npm run dev
# 浏览器打开 http://127.0.0.1:5173/ui-tuner.html
```

- 顶部切换「手机 / 平板」，对应 `max-width: 640px` 与 `min-width: 641px` 两个断点。
- 左侧选择页面；「设置弹窗」「全屏播放器」会调用应用内的调试命令打开对应浮层。
- 在预览里**按住组件就能直接拖动**，不需要先点选；拖四角缩放；方向键可微调位置。右侧可输入宽、高、X/Y、字号、圆角、内边距、外边距和间距。
- 选中组件后点「删除组件」：普通组件会被隐藏，可在左侧「已隐藏 / 删除」里恢复；自定义组件会被真正移除，可用撤销找回。
- 左侧「＋ 添加组件」可以插入文本、按钮或卡片。按钮可以绑定「首页 / 搜索 / 音乐库 / 收藏 / 最近」的跳转动作，插入后可继续拖动、缩放和改文案。
- 「保存到项目」写入 `web/src/platform/ui-layout-overrides.json`；开发服务器会立即把样式应用到预览，不会刷新页面。
- 保存后执行 `npm run build`，JSON 会随渲染层一起打包；再把 `web/dist/*` 同步到 `android/app/src/main/assets/web/`，Android 应用即使用这些样式。
- 覆盖只允许尺寸/位置/排版属性，并且只接受 px 数值；自定义组件只保存文本、类型和预设动作，不支持任意 HTML/JS 注入。

## 实现程度

| 领域 | 状态 |
| --- | --- |
| 界面 / 主题 / 多语言 / 设置页 | 原项目渲染层原样运行 |
| 本地曲库、扫描、标签、封面 | 已实现（MediaStore + SAF，启动自动扫描） |
| 播放、队列、进度事件、淡入淡出 | 已实现（Media3，模拟器实测播放进度推进） |
| 10 段均衡器、前置增益、FFT 频谱 | 已实现（自研 DSP） |
| 逐字歌词、翻译/音译、手动匹配 | 已实现 |
| 自建歌单、播放统计、下载、缓存 | 已实现（Room） |
| 网易云 / QQ / 酷狗 | 网易云较完整（含首页推荐/热门歌手/新碟），QQ/酷狗为搜索+直链+歌词 |
| 平台账号扫码登录 | 已实现：网易云二维码登录（`unikey`），QQ/酷狗账号入口保留原项目能力 |
| Subsonic / Navidrome / Jellyfin / Emby | 已实现 |
| 通知栏歌词、媒体按键、锁屏控制 | 已实现 |
| 插件系统（LX 脚本） | 已实现：本地导入/在线导入、启停、权限、卸载、JS 沙箱运行时（`lx.request/on/send/utils`），设置页可显示「已就绪」与音源 |
| 外部 HTTP API | 已实现：`/api/status`、`/api/now-playing`、`/api/control`、`/api/search`、`/api/library/tracks`、`/api/stats` |
| MCP Server | 已实现：JSON-RPC（initialize / tools/list / tools/call），5 个工具：now-playing、控制播放、搜索、按 ID 播放、统计 |
| Last.fm | 已实现：Token 授权（浏览器确认 + 轮询）、Now Playing、Scrobble（半曲/4 分钟）、Love、断开 |
| 应用更新 | 已实现：清单检查、APK 下载（进度事件）、系统安装器、发布页，状态结构对齐桌面端 |
| APE / WMA / ALAC / DSD / TAK / WV | 已实现：随包裁剪版 FFmpeg（`libsplayer_audio.so`，约 2.1 MB）转 PCM 缓存后交给 ExoPlayer |
| 听歌识曲（recognition） | 已实现：`AudioRecord` 采集 3–15 秒，8 kHz 重采样 + 12 维 chroma 本地曲库匹配，返回 top3，事件流含实时电平 |
| AI 混音（automix） | 已实现：内置 DSP 节拍/能量交叉淡入淡出，`automix:getStatus` 返回 `ready`，下载/取消接口可用 |
| 繁简转换 | 已实现：`opencc-js`，s2t/t2s/s2tw/tw2s/s2hk/hk2s/s2twp/tw2sp/t2tw/tw2t/t2hk/hk2t/jp2t/t2jp 全部可用 |
| 歌曲评论 | 已实现：网易云 / QQ / 酷狗评论直连，热门/最新分页 |
| 云盘 | 已实现：网易云云盘列表、删除、系统多选上传入口 |

## 网易云登录

网易云已对二维码登录接口加风控，扫码确认后可能返回 `8821`（请切换其他登录方式）。登录弹窗会直接提示限制，不再停在“等待扫码”。

可用两种方式登录：

- **自动获取**：打开应用内的网易云官方网页登录页，用手机号/验证码完成登录；检测到 `MUSIC_U` 后自动回填并刷新账号状态。
- **手动输入**：粘贴包含 `MUSIC_U` 的 Cookie。

## 竖屏适配

桌面端默认窗口 1280×800、`minWidth: 900`，手机竖屏的 CSS 视口通常只有 400–450px。渲染层保持原布局，只通过 `web/src/platform/android.css` 在 `max-width: 640px` 时做响应式收敛：

- 根布局按 `systemBars + displayCutout` 留出安全区，状态栏不再压住顶栏；
- 隐藏桌面窗口按钮（最小化/最大化/关闭），避免右侧被裁；
- 首页快捷卡片 4 列改 2 列、继续聆听 3 列改 1 列，Hero 标题允许两行；
- 设置弹窗铺满屏幕，左栏 70px 分类导航变成顶部横向分类栏，搜索框与关闭按钮固定可达；
- 搜索面板、评论、听歌识曲等固定宽度弹窗改为 `100vw - 16px`，不再横向溢出；
- 搜索页标题与平台切换分行，歌曲列表在窄屏隐藏序号、专辑、收藏与文件大小列，保留封面、标题、歌手与时长；
- 「我喜欢的音乐」「音乐库」「我的云盘」「下载管理」的标题、播放/上传/清空按钮与搜索框按屏幕宽度换行，按钮文案不再竖排；
- 统计页的 `300px + 自适应` 两栏改为单栏，播放时段、音质构成不再被压成一条；
- 音乐库/云盘列表在窄屏隐藏文件大小列，给歌曲标题留出宽度；
- 歌单详情头部把封面缩到 88px，标题允许两行，播放/收藏操作与搜索框自动换行；
- 补齐网易云 `likelist`、`user_subcount` 与 `v6/playlist/detail` 接口，喜欢列表和收藏歌单可正常加载；
- 播放条在窄屏隐藏工具栏，并把随机/循环收进全屏播放器，只保留上一首/播放/下一首与当前歌曲，长标题有更多宽度；
- 手机端参考旧版 [SPlayer-for-Android](https://github.com/SPlayer-Dev/SPlayer-for-Android) 重构外壳：隐藏桌面侧栏，顶部改为 Logo + 圆角搜索框 + 头像/设置 + 汉堡抽屉，底部固定「推荐 / 发现 / 收藏 / 最近」四 Tab；
- 迷你播放条改成圆角浮岛，贴在四 Tab 上方：左侧封面与标题、歌手，右侧收藏/更多/上一首/播放/下一首；
- 经典播放器在手机上改为旧版双页结构：封面信息页（模糊封面底、大圆角封面、封面内当前歌词/歌手、左对齐标题与收藏/加歌单/更多、标签/歌手/专辑、进度、传输控制）与歌词页（小封面 + 标题/歌手 + 红心、逐行歌词），左右滑动或点底部分页点切换；
- 标题行「更多」菜单保留评论、下载、播放队列与输出信息，去掉旧版底栏后功能不丢失；
- 全屏封面、全屏歌词、AM 风格三套布局仍在手机走 `MobileLayout` 单列排布，桌面端继续使用原四套分栏布局；
- 触摸设备关闭自动沉浸，顶栏/底栏常显，避免点击后控制栏刚出现又被 `mouseleave` 隐藏；布局菜单可直接切换四套布局。

MuMu 模拟器（900×1600，density 320，Android 15）竖屏实测：首页、搜索、设置、评论、听歌识曲、我喜欢的音乐、音乐库、云盘、下载管理、统计页均无横向裁切；全屏播放器四套布局、队列面板与布局切换弹层均可用，返回键可逐层关闭弹窗/全屏页。

外部 API 与 MCP 默认端口取自配置（`externalApi.port` = 14558，`mcp.port` = 14559），只监听 127.0.0.1：
```bash
adb forward tcp:14558 tcp:14558
curl http://127.0.0.1:14558/api/now-playing

adb forward tcp:14559 tcp:14559
curl -X POST http://127.0.0.1:14559/mcp \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
```

## 插件

「设置 → 插件管理 → 本地导入」选择 `examples/plugin-demo.js` 即可看到「已就绪」与音源 `demo`；搜索页选用该音源后会走同一个 JS 运行时。

插件脚本按 LX 约定编写，头部 JSDoc 声明 `@id/@name/@version/@author/@description/@homepage`，能力通过 `lx.send('inited', { sources })` 上报，动作通过 `lx.on('request', handler)` 响应（`musicSearch` / `musicUrl` / `musicLyric` / `musicPic` / `menuClick`）。

## 说明

- `_upstream/` 是分析用的原仓库快照，不参与构建，交付时可删除。
- 桌面端专有能力（任务栏歌词、灵动岛、全局快捷键、托盘）在 Android 上的等价做法与降级策略，见 `docs/02-安卓移植方案.md` 第 8、9 节。
- 听歌识曲、AI 混音、繁简转换、评论、云盘都已接线；实现方式与桌面端的差异（本地 chroma 匹配代替 afp、DSP 混音代替 ONNX）见 `docs/02-安卓移植方案.md` 12.4。

## 许可证

本项目是 [SPlayer-Next](https://github.com/SPlayer-Dev/SPlayer-Next) 的 Android 移植，遵循上游的 **GNU Affero General Public License v3.0（AGPL-3.0）**，详见 [LICENSE](LICENSE)。分发修改版或通过网络提供服务时，请同样遵守 AGPL-3.0 的源码开放要求。

APK 内还带有第三方组件 **[FFmpeg](https://ffmpeg.org/) 7.1.6**（LGPL-2.1-or-later），编译为 `libsplayer_audio.so`，仅用于 APE / WMA / DSD 等格式的兜底解码。它以独立共享库的形式随应用分发，未链接任何外部库。对应的源码与构建配方见 [`android/ffmpeg/`](android/ffmpeg/README.md)：其中 `components.sh` 列出所用的版本与组件清单，`build.sh` 会下载官方源码并校验 sha256 后构建，用户可据此自行构建兼容版本替换该库。
