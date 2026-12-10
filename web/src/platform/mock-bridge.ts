/**
 * 浏览器调试用的模拟桥
 *
 * 仅在 window.SPlayerAndroid 不存在时启用（桌面浏览器预览 / 单元调试），
 * 返回空媒体库与默认配置，让原项目界面可以完整渲染。
 * 真机运行时始终走 Kotlin 桥，不会加载这里的实现。
 */
import { defaultSystemConfig } from "@shared/defaults/settings";
import { getByPath, setByPath } from "@shared/utils/path";

/** 内存配置 */
let config: Record<string, unknown> = structuredClone(defaultSystemConfig) as unknown as Record<
  string,
  unknown
>;

const idleStatus = {
  state: "idle" as const,
  position: 0,
  duration: 0,
  volume: 1,
  speed: 1,
  isFinished: false,
};

/** 按通道返回占位数据 */
const resolveChannel = (channel: string, args: unknown[]): unknown => {
  switch (channel) {
    case "config:getAll":
      return structuredClone(config);
    case "config:get":
      return getByPath(config, String(args[0] ?? ""));
    case "config:set": {
      setByPath(config, String(args[0] ?? ""), args[1]);
      return true;
    }
    case "config:reset":
      config = structuredClone(defaultSystemConfig) as unknown as Record<string, unknown>;
      return structuredClone(config);
    case "config:replaceAll":
      config = structuredClone(args[0]) as Record<string, unknown>;
      return structuredClone(config);
    case "library:getTracks":
    case "library:getAlbums":
    case "library:getArtists":
    case "library:getRandomTracks":
    case "library:searchTracks":
    case "library:getTracksByIds":
    case "library:getAlbumTracks":
    case "library:getArtistTracks":
    case "library:getScanDirs":
    case "playlist:list":
    case "download:list":
    case "streaming:loadServers":
    case "hotkey:getAll":
    case "hotkey:getConflicts":
    case "system:listFonts":
    case "plugin:list":
    case "plugin:market":
    case "comments:sources":
    case "cache:getStats":
    case "aiModel:list":
    case "mcp:detectAgents":
      return [];
    case "library:getTrackCount":
    case "library:getRandomTrack":
      return null;
    case "library:isScanning":
      return false;
    case "player:getStatus":
      return idleStatus;
    case "player:getVolume":
      return 1;
    case "player:getFadeDuration":
      return 200;
    case "player:getFftData":
      return { ldata: [], rdata: [] };
    case "player:getStreamInfo":
      return {
        deviceName: "Android 音频输出",
        isExclusive: false,
        outputSampleRate: 48000,
        outputChannels: 2,
        outputBits: 16,
        sourceSampleRate: 44100,
        sourceBits: 16,
        isResampling: true,
        isEqualizerActive: false,
        isTempoActive: false,
        speed: 1,
        isNormalizationActive: false,
        isLimiterActive: false,
      };
    case "player:getOutputDevices":
      return [{ id: "default", name: "Android 音频输出", isDefault: true }];
    case "player:getDefaultDeviceName":
    case "player:getSelectedDeviceName":
      return "Android 音频输出";
    case "system:consumePendingAudioFiles":
      return [];
    case "system:consumePendingProtocolUrl":
      return null;
    case "window:isDesktopLyricOpen":
    case "window:isDynamicIslandOpen":
    case "window:isTaskbarLyricOpen":
    case "window:isMaximized":
    case "window:isFullscreen":
      return false;
    case "window:ready":
    case "window:startupComplete":
      return undefined;
    case "stats:getStatsSummary":
      return { plays: 0, durationMs: 0, songs: 0, albums: 0, artists: 0 };
    case "stats:getLibraryStats":
      return { songs: 0, albums: 0, artists: 0, duration: 0, size: 0 };
    case "stats:getTopTracks":
    case "stats:getRecentTracks":
    case "stats:getTopAlbums":
    case "stats:getTopArtists":
    case "stats:getPlayHistoryDaily":
    case "stats:getPlayHistoryHourly":
      return [];
    case "update:getState":
      return { phase: "idle" };
    case "externalApi:getStatus":
    case "mcp:getStatus":
      return { enabled: false, running: false };
    case "nowPlaying:requestSnapshot":
      return null;
    case "recognition:isSupported":
      return false;
    case "opencc:convert":
      return String(args[0] ?? "");
    case "opencc:convertBatch":
      return args[0] ?? [];
    default:
      return null;
  }
};

/** 安装模拟桥 */
export const installMockBridge = (): void => {
  const pending = new Map<string, (json: string) => void>();
  window.SPlayerAndroid = {
    invoke(requestId: string, channel: string, payload: string): void {
      const args = JSON.parse(payload || "[]") as unknown[];
      const callback = pending.get(requestId);
      pending.delete(requestId);
      const done = (json: string): void => {
        const fn = window.__splayerNativeResolve;
        if (fn) fn(requestId, json);
        else callback?.(json);
      };
      window.setTimeout(() => {
        try {
          done(JSON.stringify({ ok: true, data: resolveChannel(channel, args) }));
        } catch (error) {
          done(JSON.stringify({ ok: false, error: String(error) }));
        }
      }, 0);
    },
    info(): string {
      return JSON.stringify({
        platform: "android",
        installType: "apk",
        osType: "Android",
        arch: "arm64",
        release: "14",
        appVersion: "1.2.1",
      });
    },
  };
};
