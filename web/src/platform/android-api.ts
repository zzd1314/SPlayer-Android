/**
 * window.api 的 Android 实现
 *
 * 与上游 electron/preload/index.ts 暴露的对象逐项对应，方法签名保持一致，
 * 区别只是把 ipcRenderer.invoke 换成 WebView → Kotlin 的通道调用。
 * 因此渲染层组件、store、composable 无需任何改动即可运行。
 */
import { call, clearChannel, platformInfo, send, subscribe } from "./bridge";
import { convertText, convertTexts } from "./opencc";
import {
  invokePluginMenu,
  listPlugins,
  matchPluginCover,
  matchPluginLyric,
  onPluginStatus,
  reloadPlugin,
  resolvePluginUrl,
  searchPlugin,
} from "./plugin-runtime";

/** ArrayBuffer → base64 */
const toBase64 = (buffer: ArrayBuffer): string => {
  const bytes = new Uint8Array(buffer);
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
};

const info = platformInfo();

/** 每个命名空间共用的订阅包装：先清通道再注册，对应上游 removeAllListeners */
const resubscribe = <T>(channel: string, callback: (data: T) => void): (() => void) => {
  clearChannel(channel);
  return subscribe<T>(channel, callback);
};

const api = {
  automix: {
    getStatus: () => call("automix:getStatus"),
    download: (id: string) => call("automix:download", id),
    cancelDownload: () => call("automix:cancelDownload"),
    onStatus: (callback: (status: unknown) => void) => subscribe("automix:componentStatus", callback),
  },
  config: {
    get: (keyPath: string) => call("config:get", keyPath),
    set: (keyPath: string, value: unknown) => call("config:set", keyPath, value),
    getAll: () => call("config:getAll"),
    reset: () => call("config:reset"),
    replaceAll: (config: unknown) => call("config:replaceAll", config),
    exportToFile: (payload: unknown) => call("config:exportToFile", payload),
    importFromFile: () => call("config:importFromFile"),
  },
  player: {
    prepareNext: (
      id: string,
      source: string,
      startMs?: number,
      preference?: string,
      options?: unknown,
    ) => call("player:prepareNext", id, source, startMs, preference, options),
    cancelPrepared: (id: string) => call("player:cancelPrepared", id),
    transitionPrepared: (
      id: string,
      source: string,
      remainingMs: number,
      preference: unknown,
      options: unknown,
      mode?: string,
    ) =>
      call("player:transitionPrepared", id, source, remainingMs, preference, options, mode),
    load: (source: string, options?: unknown) => call("player:load", source, options ?? {}),
    play: () => call("player:play"),
    pause: () => call("player:pause"),
    stop: () => call("player:stop"),
    seek: (position: number, restartRound?: boolean) =>
      call("player:seek", position, restartRound),
    setVolume: (volume: number) => call("player:setVolume", volume),
    setPauseOnDeviceSwitch: (enabled: boolean) => call("player:setPauseOnDeviceSwitch", enabled),
    getVolume: () => call("player:getVolume"),
    setFadeDuration: (ms: number) => call("player:setFadeDuration", ms),
    getFadeDuration: () => call("player:getFadeDuration"),
    getStatus: () => call("player:getStatus"),
    getStreamInfo: () => call("player:getStreamInfo"),
    getFftData: () => call("player:getFftData"),
    setFftEnabled: (enabled: boolean) => call("player:setFftEnabled", enabled),
    setNormalizationEnabled: (enabled: boolean) => call("player:setNormalizationEnabled", enabled),
    setEqualizerEnabled: (enabled: boolean) => call("player:setEqualizerEnabled", enabled),
    setEqualizerBands: (gainsDb: number[]) => call("player:setEqualizerBands", gainsDb),
    setPreampGain: (preampDb: number) => call("player:setPreampGain", preampDb),
    setSpeed: (speed: number) => call("player:setSpeed", speed),
    setPitch: (semitones: number) => call("player:setPitch", semitones),
    setPitchSync: (sync: boolean) => call("player:setPitchSync", sync),
    reinit: () => call("player:reinit"),
    getOutputDevices: () => call("player:getOutputDevices"),
    getDefaultDeviceName: () => call("player:getDefaultDeviceName"),
    setOutputDevice: (deviceId: string | null, pauseBeforeSwitch = false) =>
      call("player:setOutputDevice", deviceId, pauseBeforeSwitch),
    getSelectedDeviceName: () => call("player:getSelectedDeviceName"),
    getCoverRaw: () => call("player:getCoverRaw"),
    readLyricFile: (filePath: string) => call("player:readLyricFile", filePath),
    syncPlayMode: (repeatMode: string, shuffleMode: string) =>
      send("player:syncPlayMode", repeatMode, shuffleMode),
    syncQueueIndex: (index: number) => send("player:syncQueueIndex", index),
    syncLikeState: (liked: boolean) => send("player:syncLikeState", liked),
    dispatch: (type: string) => send("player:dispatch", type),
    respondQueue: (requestId: string, snapshot: unknown) =>
      send("player:respondQueue", requestId, snapshot),
    respondSeek: (requestId: string, success: boolean) =>
      send("player:respondSeek", requestId, success),
    onEvent: (callback: (event: unknown) => void) => subscribe("player:event", callback),
  },
  system: {
    installType: info.installType,
    platform: info.platform,
    osInfo: { type: info.osType, arch: info.arch, release: info.release },
    toggleDevTools: () => call("system:toggleDevTools"),
    showInExplorer: (filePath: string) => call("system:showInExplorer", filePath),
    copyTrackFile: (track: unknown) => call("system:copyTrackFile", track),
    openLogsDir: () => call("system:openLogsDir"),
    setLocale: (locale: string) => send("system:setLocale", locale),
    focusMainWindow: () => call("system:focusMainWindow"),
    openSettings: (category?: string, highlight?: string) =>
      call("system:openSettings", category, highlight),
    onOpenSettings: (callback: (payload: unknown) => void) =>
      subscribe("system:openSettings", callback),
    listFonts: () => call("system:listFonts"),
    isSystemDark: () => call<boolean>("system:isSystemDark"),
    onSystemDarkChange: (callback: (dark: boolean) => void) =>
      subscribe("system:darkModeChange", callback),
    fetchRemoteBytes: (url: string) => call("system:fetchRemoteBytes", url),
    saveFile: (data: ArrayBuffer, defaultName: string, title: string) =>
      call("system:saveFile", toBase64(data), defaultName, title),
    relaunch: () => call("system:relaunch"),
    testNetworkProxy: () => call("system:testNetworkProxy"),
    onProtocolUrl: (callback: (url: string) => void) => subscribe("protocol:orpheus", callback),
    consumePendingProtocolUrl: () => call("system:consumePendingProtocolUrl"),
    onOpenFiles: (callback: (files: string[]) => void) => subscribe("system:open-files", callback),
    consumePendingAudioFiles: () => call("system:consumePendingAudioFiles"),
    /** Android 上 WebView 的 File 没有绝对路径，返回 content:// 或文件名 */
    getPathForFile: (file: File): string => {
      const path = (file as File & { path?: string }).path;
      return path || file.name;
    },
  },
  library: {
    scan: (incremental?: boolean) => call("library:scan", incremental),
    cancelScan: () => call("library:cancelScan"),
    getTracks: () => call("library:getTracks"),
    getAlbums: () => call("library:getAlbums"),
    getArtists: () => call("library:getArtists"),
    getAlbumTracks: (albumName: string) => call("library:getAlbumTracks", albumName),
    getArtistTracks: (artistName: string) => call("library:getArtistTracks", artistName),
    getTracksByIds: (ids: string[]) => call("library:getTracksByIds", ids),
    searchTracks: (query: string) => call("library:searchTracks", query),
    quickSearch: (keyword: string) => call("library:quickSearch", keyword),
    getTrackCount: () => call("library:getTrackCount"),
    getRandomTrack: () => call("library:getRandomTrack"),
    getRandomTracks: (limit: number) => call("library:getRandomTracks", limit),
    isScanning: () => call("library:isScanning"),
    addScanDir: () => call("library:addScanDir"),
    removeScanDir: (dir: string) => call("library:removeScanDir", dir),
    getScanDirs: () => call("library:getScanDirs"),
    deleteTracks: (paths: string[]) => call("library:deleteTracks", paths),
    readTags: (path: string) => call("library:readTags", path),
    writeTags: (edits: unknown[]) => call("library:writeTags", edits),
    pickCoverImage: () => call("library:pickCoverImage"),
    fetchArtistAvatar: (artistName: string) => call("library:fetchArtistAvatar", artistName),
    prefetchArtistAvatars: (artistNames: string[]) =>
      call("library:prefetchArtistAvatars", artistNames),
    onScanProgress: (callback: (progress: unknown) => void) =>
      subscribe("library:scanProgress", callback),
  },
  playlist: {
    list: () => call("playlist:list"),
    get: (id: string) => call("playlist:get", id),
    create: (input: unknown) => call("playlist:create", input),
    update: (id: string, input: unknown) => call("playlist:update", id, input),
    remove: (id: string) => call("playlist:remove", id),
    addTracks: (id: string, trackIds: string[]) => call("playlist:addTracks", id, trackIds),
    removeTracks: (id: string, trackIds: string[]) => call("playlist:removeTracks", id, trackIds),
    importLegacy: (records: unknown[]) => call("playlist:importLegacy", records),
    clear: () => call("playlist:clear"),
  },
  window: {
    ready: () => call("window:ready"),
    startupComplete: () => call("window:startupComplete"),
    startupFailed: (error: string) => send("window:startupFailed", error),
    setPlayerExpanded: (expanded: boolean) => send("window:setPlayerExpanded", expanded),
    setSystemTheme: (payload: { dark: boolean; background: string }) =>
      send("window:setTheme", payload),
    toggleDesktopLyric: () => call("window:toggleDesktopLyric"),
    closeDesktopLyric: () => call("window:closeDesktopLyric"),
    isDesktopLyricOpen: () => call("window:isDesktopLyricOpen"),
    onDesktopLyricVisibilityChange: (callback: (open: boolean) => void) =>
      subscribe("desktopLyric:visibilityChange", callback),
    toggleDynamicIsland: () => call("window:toggleDynamicIsland"),
    closeDynamicIsland: () => call("window:closeDynamicIsland"),
    isDynamicIslandOpen: () => call("window:isDynamicIslandOpen"),
    onDynamicIslandVisibilityChange: (callback: (open: boolean) => void) =>
      subscribe("dynamicIsland:visibilityChange", callback),
    toggleTaskbarLyric: () => call("window:toggleTaskbarLyric"),
    closeTaskbarLyric: () => call("window:closeTaskbarLyric"),
    isTaskbarLyricOpen: () => call("window:isTaskbarLyricOpen"),
    onTaskbarLyricVisibilityChange: (callback: (open: boolean) => void) =>
      subscribe("taskbarLyric:visibilityChange", callback),
    minimize: () => send("window:minimize"),
    toggleMaximize: () => send("window:toggleMaximize"),
    isMaximized: () => call("window:isMaximized"),
    onMaximizeChange: (callback: (maximized: boolean) => void) =>
      subscribe("window:maximizeChange", callback),
    toggleFullscreen: () => send("window:toggleFullscreen"),
    isFullscreen: () => call("window:isFullscreen"),
    onFullscreenChange: (callback: (fullscreen: boolean) => void) =>
      subscribe("window:fullscreenChange", callback),
    hide: () => send("window:hide"),
    quit: () => send("window:quit"),
  },
  desktopLyric: {
    onConfigChange: (callback: (config: unknown) => void) =>
      subscribe("desktopLyric:configChange", callback),
    setHeight: (height: number) => call("desktopLyric:setHeight", height),
    setLayout: (orientation: string, fixedSize: number) =>
      call("desktopLyric:setLayout", orientation, fixedSize),
    setUnlockButtonBounds: (bounds: unknown) => send("desktopLyric:setUnlockButtonBounds", bounds),
    move: (x: number, y: number) => send("desktopLyric:move", x, y),
    saveState: () => send("desktopLyric:saveState"),
    onCursorInside: (callback: (inside: boolean) => void) =>
      subscribe("desktopLyric:cursorInside", callback),
  },
  dynamicIsland: {
    onConfigChange: (callback: (config: unknown) => void) =>
      subscribe("dynamicIsland:configChange", callback),
    move: (x: number, y: number) => send("dynamicIsland:move", x, y),
    saveState: () => send("dynamicIsland:saveState"),
    resize: (width: number) => send("dynamicIsland:resize", width),
    setShape: (width: number | null) => send("dynamicIsland:setShape", width),
    setHeight: (height: number) => send("dynamicIsland:setHeight", height),
    getMode: () => call("dynamicIsland:getMode"),
    onModeChange: (callback: (mode: string) => void) => subscribe("dynamicIsland:modeChange", callback),
    onCursorInside: (callback: (inside: boolean) => void) =>
      subscribe("dynamicIsland:cursorInside", callback),
  },
  taskbarLyric: {
    setContentWidth: (width: number) => send("taskbarLyric:setContentWidth", width),
    onLayout: (callback: (data: unknown) => void) => subscribe("taskbarLyric:layout", callback),
    onConfigChange: (callback: (config: unknown) => void) =>
      subscribe("taskbarLyric:configChange", callback),
  },
  plugins: {
    setPermission: (id: string, grant: string, enabled: boolean) =>
      call("plugin:setPermission", id, grant, enabled),
    list: (_waitForPluginId?: string) => listPlugins(),
    install: (filePath: string) => call("plugin:install", filePath),
    pickAndInstall: () => call("plugin:pickAndInstall"),
    installFromUrl: (url: string) => call("plugin:installFromUrl", url),
    uninstall: (id: string) => call("plugin:uninstall", id),
    setEnabled: async (id: string, enabled: boolean) => {
      await call("plugin:setEnabled", id, enabled);
      await reloadPlugin(id);
    },
    setSetting: (id: string, key: string, value: unknown) =>
      call("plugin:setSetting", id, key, value),
    checkUpdate: (id: string) => call("plugin:checkUpdate", id),
    applyUpdate: (id: string) => call("plugin:applyUpdate", id),
    search: (args: unknown) => searchPlugin(args as Record<string, any>),
    resolveUrl: (args: unknown) => resolvePluginUrl(args as Record<string, any>),
    invokeMenu: (args: unknown) => invokePluginMenu(args as Record<string, any>),
    matchLyric: (args: unknown) => matchPluginLyric(args as Record<string, any>),
    matchCover: (args: unknown) => matchPluginCover(args as Record<string, any>),
    market: () => call("plugin:market"),
    onStatus: (callback: (info: unknown) => void) => {
      const offNative = subscribe("plugin:status", callback);
      const offLocal = onPluginStatus(callback as (info: Record<string, any>) => void);
      return () => {
        offNative();
        offLocal();
      };
    },
  },
  apis: {
    call: (platform: string, name: string, params?: Record<string, unknown>) =>
      call("apis:call", platform, name, params ?? {}),
    clearSession: (platform: string) => call("apis:clearSession", platform),
    openLoginWeb: (platform: string) => call("apis:openLoginWeb", platform),
    setCookie: (platform: string, cookie: string) => call("apis:setCookie", platform, cookie),
  },
  cloud: {
    pickSongs: () => call("cloud:pickSongs"),
    uploadSong: (path: string, uploadId: string) => call("cloud:uploadSong", path, uploadId),
    onUploadProgress: (callback: (progress: unknown) => void) =>
      subscribe("cloud:upload-progress", callback),
  },
  lyrics: {
    matchById: (platform: string, id: string, track?: unknown, prefetch?: boolean) =>
      call("lyrics:matchById", platform, id, track, prefetch),
    matchByQuery: (platform: string, track: unknown) => call("lyrics:matchByQuery", platform, track),
    forgetMatch: (track: unknown, platform: string) =>
      call("lyrics:forgetMatch", track, platform),
    rememberMatch: (track: unknown, platform: string, id: string) =>
      call("lyrics:rememberMatch", track, platform, id),
    searchCandidates: (platform: string, keyword: string, track: unknown) =>
      call("lyrics:searchCandidates", platform, keyword, track),
    fetchTTMLById: (id: string) => call("lyrics:fetchTTMLById", id),
    getManualMatch: (track: unknown) => call("lyrics:getManualMatch", track),
    setManualMatch: (track: unknown, match: unknown) =>
      call("lyrics:setManualMatch", track, match),
    clearManualMatch: (track: unknown) => call("lyrics:clearManualMatch", track),
    fetchTTMLOverlay: (track: unknown, platform: string) =>
      call("lyrics:fetchTTMLOverlay", track, platform),
    searchTTML: (track: unknown) => call("lyrics:searchTTML", track),
    matchLocalLyric: (track: unknown, order: readonly string[]) =>
      call("lyrics:matchLocalLyric", track, order),
    pickLyricRepoDir: () => call("lyrics:pickLyricRepoDir"),
  },
  opencc: {
    // 简繁转换在渲染层本地完成，不依赖 Node 原生模块
    convert: async (text: string, config: unknown) => convertText(text, String(config ?? "none")),
    convertBatch: async (texts: string[], config: unknown) =>
      convertTexts(texts, String(config ?? "none")),
  },
  comments: {
    sources: () => call("comments:sources"),
    get: (args: unknown) => call("comments:get", args),
  },
  download: {
    start: (req: unknown) => call("download:start", req),
    startMany: (reqs: unknown[]) => call("download:startMany", reqs),
    cancel: (taskId: string) => call("download:cancel", taskId),
    retry: (req: unknown) => call("download:retry", req),
    submitResolution: (taskId: string, res: unknown) =>
      call("download:submitResolution", taskId, res),
    failResolution: (taskId: string) => call("download:failResolution", taskId),
    remove: (taskId: string) => call("download:remove", taskId),
    clearFinished: () => call("download:clearFinished"),
    list: () => call("download:list"),
    lookup: (track: unknown) => call("download:lookup", track),
    pickDir: () => call("download:pickDir"),
    getDir: () => call("download:getDir"),
    resetDir: () => call("download:resetDir"),
    onProgress: (callback: (data: unknown) => void) => subscribe("download:progress", callback),
    onState: (callback: (task: unknown) => void) => subscribe("download:state", callback),
    onResolve: (callback: (payload: unknown) => void) =>
      resubscribe("download:resolve", callback),
  },
  nowPlaying: {
    update: (payload: unknown) => send("nowPlaying:update", payload),
    requestSnapshot: () => call("nowPlaying:requestSnapshot"),
    setLyricOffset: (trackId: string, offsetMs: number) =>
      send("nowPlaying:setLyricOffset", trackId, offsetMs),
    onTrackChange: (callback: (data: unknown) => void) =>
      subscribe("nowPlaying:track-change", callback),
    onLyricChange: (callback: (snapshot: unknown) => void) =>
      subscribe("nowPlaying:lyric-change", callback),
    onPositionSync: (callback: (data: unknown) => void) =>
      subscribe("nowPlaying:position-sync", callback),
    onLyricOffsetChange: (callback: (data: unknown) => void) =>
      subscribe("nowPlaying:lyric-offset-change", callback),
  },
  motionCover: {
    resolve: async (_track: unknown, _source: string): Promise<string | null> => null,
  },
  theme: {
    // 原生返回 { path, dataUrl }，而渲染层按桌面端契约期望拿到一个可直接赋给 img.src 的字符串
    pickBackgroundImage: async (): Promise<string> => {
      const result = await call<{ path?: string; dataUrl?: string } | string>(
        "theme:pickBackgroundImage",
      );
      if (typeof result === "string") return result;
      return result?.path || result?.dataUrl || "";
    },
    clearBackgroundImages: () => call("theme:clearBackgroundImages"),
  },
  cache: {
    getStats: () => call("cache:getStats"),
    clear: (id: string) => call("cache:clear", id),
    clearAllByKind: (kind: string) => call("cache:clearAllByKind", kind),
    getDir: () => call("cache:getDir"),
    pickDir: () => call("cache:pickDir"),
    resetDir: () => call("cache:resetDir"),
    song: {
      lookup: (cacheKey: string) => call("cache:song:lookup", cacheKey),
      fetch: (cacheKey: string, source: string, streamUrl: string, preloadId?: string) =>
        call("cache:song:fetch", cacheKey, source, streamUrl, preloadId),
      cancel: (cacheKey: string) => call("cache:song:cancel", cacheKey),
    },
  },
  streaming: {
    getFavorite: (serverId: string, trackId: string) =>
      call("streaming:getFavorite", serverId, trackId),
    setFavorite: (serverId: string, trackId: string, favorite: boolean) =>
      call("streaming:setFavorite", serverId, trackId, favorite),
    onFavoriteChanged: (callback: (change: unknown) => void) =>
      resubscribe("streaming:favoriteChanged", callback),
    onSyncState: (callback: (state: unknown) => void) =>
      resubscribe("streaming:syncState", callback),
    loadServers: () => call("streaming:loadServers"),
    addServer: (input: unknown) => call("streaming:addServer", input),
    updateServer: (serverId: string, input: unknown) =>
      call("streaming:updateServer", serverId, input),
    removeServer: (serverId: string) => call("streaming:removeServer", serverId),
    setActiveServer: (serverId: string | null) => call("streaming:setActiveServer", serverId),
    testConnection: (input: unknown, serverId?: string) =>
      call("streaming:testConnection", input, serverId),
    connect: (serverId: string) => call("streaming:connect", serverId),
    disconnect: (serverId: string) => call("streaming:disconnect", serverId),
    getSnapshot: (serverId: string) => call("streaming:getSnapshot", serverId),
    sync: (serverId: string, force?: boolean) => call("streaming:sync", serverId, force),
    onLibraryUpdated: (callback: (serverId: string) => void) =>
      resubscribe("streaming:libraryUpdated", callback),
    search: (serverId: string, query: string) => call("streaming:search", serverId, query),
    getAlbumSongs: (serverId: string, albumId: string) =>
      call("streaming:getAlbumSongs", serverId, albumId),
    getPlaylistSongs: (serverId: string, playlistId: string) =>
      call("streaming:getPlaylistSongs", serverId, playlistId),
    getArtistAlbums: (serverId: string, artistId: string) =>
      call("streaming:getArtistAlbums", serverId, artistId),
    getArtistSongs: (serverId: string, artistId: string) =>
      call("streaming:getArtistSongs", serverId, artistId),
    getLyrics: (serverId: string, trackId: string, hint?: unknown) =>
      call("streaming:getLyrics", serverId, trackId, hint),
  },
  recognition: {
    isSupported: () => call("recognition:isSupported"),
    start: (config: unknown) => call("recognition:start", config),
    cancel: () => call("recognition:cancel"),
    submitPcm: (pcm: Float32Array) => call("recognition:submitPcm", Array.from(pcm)),
    onEvent: (callback: (event: unknown) => void) => resubscribe("recognition:event", callback),
  },
  lastfm: {
    connect: () => call("lastfm:connect"),
    cancelConnect: () => call("lastfm:cancelConnect"),
    disconnect: () => call("lastfm:disconnect"),
    getStatus: () => call("lastfm:getStatus"),
    love: (artist: string, track: string, loved: boolean) =>
      call("lastfm:love", artist, track, loved),
  },
  externalApi: {
    restart: () => call("externalApi:restart"),
    getStatus: () => call("externalApi:getStatus"),
    onStatus: (callback: (status: unknown) => void) => resubscribe("externalApi:status", callback),
  },
  mcp: {
    restart: () => call("mcp:restart"),
    getStatus: () => call("mcp:getStatus"),
    getClientConfigParams: () => call("mcp:getClientConfigParams"),
    detectAgents: () => call("mcp:detectAgents"),
    injectAgentConfig: (agentId: string, params: unknown) =>
      call("mcp:injectAgentConfig", agentId, params),
    onStatus: (callback: (status: unknown) => void) => resubscribe("mcp:status", callback),
  },
  aiModel: {
    list: () => call("aiModel:list"),
    save: (input: unknown) => call("aiModel:save", input),
    remove: (id: string) => call("aiModel:remove", id),
    setActive: (id: string | null) => call("aiModel:setActive", id),
  },
  update: {
    getState: () => call("update:getState"),
    check: (manual: boolean) => call("update:check", manual),
    download: () => call("update:download"),
    install: () => call("update:install"),
    openDownloadPage: () => call("update:openDownloadPage"),
    onEvent: (callback: (event: unknown) => void) => subscribe("update:event", callback),
  },
  stats: {
    recordPlay: (event: unknown) => send("stats:recordPlay", event),
    recordFavorite: (event: unknown) => send("stats:recordFavorite", event),
    getStatsSummary: () => call("stats:getStatsSummary"),
    getTopTracks: (limit: number) => call("stats:getTopTracks", limit),
    getRecentTracks: (limit: number) => call("stats:getRecentTracks", limit),
    getLibraryStats: () => call("stats:getLibraryStats"),
    getPlayHistoryDaily: (days: number) => call("stats:getPlayHistoryDaily", days),
    getPlayHistoryHourly: () => call("stats:getPlayHistoryHourly"),
    getTopAlbums: (limit: number) => call("stats:getTopAlbums", limit),
    getTopArtists: (limit: number) => call("stats:getTopArtists", limit),
  },
  hotkey: {
    getAll: () => call("hotkey:getAll"),
    set: (id: string, binding: unknown) => call("hotkey:set", id, binding),
    reset: (id?: string) => call("hotkey:reset", id),
    setGlobalEnabled: (enabled: boolean) => call("hotkey:setGlobalEnabled", enabled),
    probe: (accelerator: string) => call("hotkey:probe", accelerator),
    setRecording: (recording: boolean) => call("hotkey:setRecording", recording),
    getConflicts: () => call("hotkey:getConflicts"),
    onTrigger: (callback: (id: string) => void) => subscribe("hotkey:trigger", callback),
    onConflicts: (callback: (conflicts: unknown[]) => void) =>
      subscribe("hotkey:conflicts", callback),
  },
};

/** 安装到 window */
export const installAndroidApi = (): void => {
  (window as unknown as { api: typeof api }).api = api;
  // AboutSettings 读取 electron.process.versions，这里给出安卓运行时的等价信息
  if (!window.electron) {
    window.electron = {
      process: {
        versions: {
          electron: "Android",
          chrome: navigator.userAgent.match(/Chrome\/([\d.]+)/)?.[1] ?? "-",
          node: "-",
          v8: "-",
        },
      },
    };
  }
};

export type SPlayerApi = typeof api;
