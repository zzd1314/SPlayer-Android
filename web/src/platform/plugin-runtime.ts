/**
 * 插件运行时
 *
 * 桌面端把插件脚本放进 Node worker 里跑；安卓没有 Node，
 * 这里用 WebView 内的函数沙箱执行同一批 LX 风格脚本，
 * 通过原生桥完成网络请求与读写本地存储，其余行为尽量与 lx-shim 对齐。
 */

import { call } from "./bridge";

/** 与 shared/types/plugin.ts 对齐的宽松类型 */
type AnyRecord = Record<string, any>;

interface SourceCapability {
  name: string;
  actions: string[];
  qualities?: string[];
}

interface RuntimeEntry {
  id: string;
  info: AnyRecord;
  script: string;
  api: HostApi;
  sources: Record<string, SourceCapability>;
  settings: PluginSettingItem[];
  menus: AnyRecord[];
  handlers: Map<string, (req: AnyRecord) => unknown>;
  ready: boolean;
  error?: string;
}

interface PluginSettingItem {
  key: string;
  type: "switch" | "number" | "text" | "select";
  label: string;
  description?: string;
  default: boolean | number | string;
  min?: number;
  max?: number;
  options?: { label: string; value: string }[];
}

interface HostApi {
  readonly pluginId: string;
  readonly apiLevel: number;
  readonly locale: string;
  readonly appVersion: string;
  request: (url: string, opts?: AnyRecord) => Promise<AnyRecord>;
  register: (args: AnyRecord) => void;
  on: (action: string, handler: (req: AnyRecord) => unknown) => void;
  log: Record<string, (...args: unknown[]) => void>;
  storage: {
    get: (key: string) => Promise<unknown>;
    set: (key: string, value: unknown) => Promise<void>;
    remove: (key: string) => Promise<void>;
    keys: () => Promise<string[]>;
  };
  getSetting: (key: string) => unknown;
  player: AnyRecord;
  music: AnyRecord;
  api: { call: (...args: unknown[]) => Promise<unknown> };
  notify: (message: string) => Promise<void>;
  onSettingChange: (key: string, handler: (value: unknown) => void) => void;
}

const registry = new Map<string, RuntimeEntry>();
const statusListeners = new Set<(info: AnyRecord) => void>();

/** 本地存储前缀 */
const storageKey = (id: string, key?: string): string =>
  `splayer.plugin.${id}${key ? `.${key}` : ""}`;

const readJson = <T>(key: string, fallback: T): T => {
  try {
    const raw = window.localStorage.getItem(key);
    return raw ? (JSON.parse(raw) as T) : fallback;
  } catch {
    return fallback;
  }
};

const writeJson = (key: string, value: unknown): void => {
  try {
    window.localStorage.setItem(key, JSON.stringify(value));
  } catch {
    /* 配额满时静默失败 */
  }
};

// ---------------------------------------------------------------------------
// LX 兼容层
// ---------------------------------------------------------------------------

/** MD5（十六进制），插件里常用于签名 */
const md5 = (input: string | Uint8Array): string => {
  const bytes = typeof input === "string" ? new TextEncoder().encode(input) : input;
  const length = bytes.length;
  const words: number[] = new Array((((length + 8) >> 6) + 1) * 16).fill(0);
  for (let i = 0; i < length; i++) words[i >> 2] |= bytes[i] << ((i % 4) << 3);
  words[length >> 2] |= 0x80 << ((length % 4) << 3);
  const bitLength = length * 8;
  words[words.length - 2] = bitLength >>> 0;
  words[words.length - 1] = Math.floor(bitLength / 0x100000000) >>> 0;

  let a = 0x67452301;
  let b = 0xefcdab89;
  let c = 0x98badcfe;
  let d = 0x10325476;

  const constants: number[] = [];
  for (let i = 0; i < 64; i++) {
    constants[i] = Math.floor(Math.abs(Math.sin(i + 1)) * 0x100000000) >>> 0;
  }

  for (let i = 0; i < words.length; i += 16) {
    const oa = a;
    const ob = b;
    const oc = c;
    const od = d;
    for (let j = 0; j < 64; j++) {
      let f: number;
      let g: number;
      if (j < 16) {
        f = (b & c) | (~b & d);
        g = j;
      } else if (j < 32) {
        f = (d & b) | (~d & c);
        g = (5 * j + 1) % 16;
      } else if (j < 48) {
        f = b ^ c ^ d;
        g = (3 * j + 5) % 16;
      } else {
        f = c ^ (b | ~d);
        g = (7 * j) % 16;
      }
      const rotateBy = [7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21][
        (j >> 4) * 4 + (j % 4)
      ];
      const sum = (a + f + constants[j] + (words[i + g] | 0)) | 0;
      const rotated = ((sum << rotateBy) | (sum >>> (32 - rotateBy))) | 0;
      a = d;
      d = c;
      c = b;
      b = (b + rotated) | 0;
    }
    a = (a + oa) | 0;
    b = (b + ob) | 0;
    c = (c + oc) | 0;
    d = (d + od) | 0;
  }

  const hex = (value: number): string => {
    let out = "";
    for (let i = 0; i < 4; i++) out += ((value >>> (i * 8)) & 0xff).toString(16).padStart(2, "0");
    return out;
  };
  return hex(a) + hex(b) + hex(c) + hex(d);
};
/** 十六进制字符串转字节 */
const fromHex = (value: string): Uint8Array => {
  const clean = value.replace(/[^0-9a-f]/gi, "");
  const out = new Uint8Array(clean.length / 2);
  for (let i = 0; i < out.length; i++) {
    out[i] = parseInt(clean.slice(i * 2, i * 2 + 2), 16);
  }
  return out;
};

/** 字节转 base64 */
const toBase64 = (bytes: Uint8Array): string => {
  let binary = "";
  bytes.forEach((b) => (binary += String.fromCharCode(b)));
  return btoa(binary);
};

/** base64 转字节 */
const fromBase64 = (value: string): Uint8Array =>
  Uint8Array.from(atob(value), (c) => c.charCodeAt(0));

/** 创建 lx 兼容对象 */
const createLx = (entry: RuntimeEntry): AnyRecord => {
  const lx: AnyRecord = {
    EVENT_NAMES: {
      request: "request",
      inited: "inited",
      updateAlert: "updateAlert",
    },
    env: "desktop",
    version: "2.0.0",
    currentScriptInfo: {
      name: entry.info?.manifest?.name ?? entry.id,
      description: entry.info?.manifest?.description ?? "",
      version: entry.info?.manifest?.version ?? "0.0.0",
      author: entry.info?.manifest?.author ?? "",
      homepage: entry.info?.manifest?.homepage ?? "",
      rawScript: entry.script,
    },
    request: entry.api.request,
    on: entry.api.on,
    send: (event: string, data: AnyRecord) => {
      if (event === "inited" && data) {
        if (data.status === false) {
          entry.error = data.message || "插件初始化失败";
        } else if (data.sources) {
          entry.sources = normalizeSources(data.sources);
          entry.ready = true;
          notifyStatus(entry);
        }
      }
      if (event === "updateAlert" && data) {
        entry.info.updateInfo = {
          version: data.log ? undefined : undefined,
          log: data.log ?? "",
          updateUrl: data.updateUrl ?? "",
          updatedAt: Date.now(),
        };
        notifyStatus(entry);
      }
      return Promise.resolve();
    },
    utils: {
      buffer: {
        from: (value: string | ArrayBuffer | Uint8Array, encoding: string = "utf8") => {
          if (value instanceof Uint8Array) return value;
          if (value instanceof ArrayBuffer) return new Uint8Array(value);
          if (encoding === "base64") return fromBase64(value);
          if (encoding === "hex") return fromHex(value);
          return new TextEncoder().encode(value);
        },
        bufToString: (buffer: Uint8Array | ArrayBuffer, encoding: string = "utf8") => {
          const bytes = buffer instanceof Uint8Array ? buffer : new Uint8Array(buffer);
          if (encoding === "base64") return toBase64(bytes);
          if (encoding === "hex") {
            return Array.from(bytes)
              .map((b) => b.toString(16).padStart(2, "0"))
              .join("");
          }
          return new TextDecoder(encoding === "utf8" ? "utf-8" : encoding).decode(bytes);
        },
      },
      crypto: {
        md5,
        randomBytes: (size: number) => {
          const bytes = new Uint8Array(size);
          crypto.getRandomValues(bytes);
          return bytes;
        },
        aesEncrypt: (buffer: Uint8Array, mode: string, key: Uint8Array, iv: Uint8Array) => {
          // WebView 内没有同步 AES，返回原文并由调用方自行降级
          void mode;
          void key;
          void iv;
          return buffer;
        },
        aesDecrypt: (buffer: Uint8Array) => buffer,
        rsaEncrypt: (buffer: Uint8Array) => buffer,
      },
    },
    storage: entry.api.storage,
    getSetting: entry.api.getSetting,
    onSettingChange: entry.api.onSettingChange,
  };
  return lx;
};

/** 归一化插件上报的音源能力 */
const normalizeSources = (raw: AnyRecord): Record<string, SourceCapability> => {
  const out: Record<string, SourceCapability> = {};
  Object.keys(raw ?? {}).forEach((key) => {
    const item = raw[key] ?? {};
    out[key] = {
      name: item.name ?? key,
      actions: Array.isArray(item.actions) ? item.actions : [],
      qualities: Array.isArray(item.qualitys)
        ? item.qualitys
        : Array.isArray(item.qualities)
          ? item.qualities
          : undefined,
    };
  });
  return out;
};

// ---------------------------------------------------------------------------
// 宿主 API
// ---------------------------------------------------------------------------

const createHostApi = (entry: RuntimeEntry): HostApi => {
  const api: HostApi = {
    pluginId: entry.id,
    apiLevel: 1,
    locale: "zh-CN",
    appVersion: "1.2.1",
    request: async (url, opts = {}) => {
      const method = (opts.method ?? "GET").toUpperCase();
      const headers: Record<string, string> = opts.headers ?? {};
      let body: string | undefined;
      if (opts.body !== undefined && opts.body !== null) {
        body = typeof opts.body === "string" ? opts.body : JSON.stringify(opts.body);
      }
      const response = await fetch(url, {
        method,
        headers,
        body: method === "GET" || method === "HEAD" ? undefined : body,
        redirect: "follow",
      });
      const text = await response.text();
      let parsed: unknown = text;
      const wantsJson =
        opts.format === "json" ||
        opts.responseType === "json" ||
        /json/i.test(response.headers.get("content-type") ?? "");
      if (wantsJson) {
        try {
          parsed = JSON.parse(text);
        } catch {
          parsed = text;
        }
      }
      return {
        statusCode: response.status,
        status: response.status,
        headers: Object.fromEntries(response.headers.entries()),
        body: parsed,
      };
    },
    register: (args) => {
      if (!args) return;
      if (args.sources) entry.sources = { ...entry.sources, ...normalizeSources(args.sources) };
      if (Array.isArray(args.settings)) entry.settings = args.settings;
      if (Array.isArray(args.menus)) entry.menus = args.menus;
      if (Object.keys(entry.sources).length > 0) entry.ready = true;
      notifyStatus(entry);
    },
    on: (action, handler) => {
      entry.handlers.set(action, handler as (req: AnyRecord) => unknown);
    },
    log: {
      // 插件脚本习惯直接调用 console.log，这里必须补齐 log（以及常用的 trace/dir），
      // 否则会报 "console.log is not a function" 导致插件加载失败
      log: (...args) => console.log(`[plugin:${entry.id}]`, ...args),
      debug: (...args) => console.debug(`[plugin:${entry.id}]`, ...args),
      info: (...args) => console.info(`[plugin:${entry.id}]`, ...args),
      warn: (...args) => console.warn(`[plugin:${entry.id}]`, ...args),
      error: (...args) => console.error(`[plugin:${entry.id}]`, ...args),
      trace: (...args) => console.debug(`[plugin:${entry.id}]`, ...args),
      dir: (...args) => console.log(`[plugin:${entry.id}]`, ...args),
    },
    storage: {
      get: async (key) => readJson(storageKey(entry.id, key), null),
      set: async (key, value) => writeJson(storageKey(entry.id, key), value),
      remove: async (key) => window.localStorage.removeItem(storageKey(entry.id, key)),
      keys: async () =>
        Object.keys(window.localStorage)
          .filter((key) => key.startsWith(`splayer.plugin.${entry.id}.`))
          .map((key) => key.replace(`splayer.plugin.${entry.id}.`, "")),
    },
    getSetting: (key) => {
      const values = entry.info.settingsValues ?? {};
      if (key in values) return values[key];
      return entry.settings.find((item) => item.key === key)?.default;
    },
    player: {
      on: () => undefined,
      play: () => call("player:play"),
      pause: () => call("player:pause"),
      next: () => call("player:next"),
      prev: () => call("player:prev"),
      seek: (position: number) => call("player:seek", position),
      setVolume: (volume: number) => call("player:setVolume", volume),
      getPosition: async () => {
        const status = await call<{ position?: number }>("player:getStatus");
        return status?.position ?? 0;
      },
      stop: () => call("player:stop"),
      getStatus: () => call("player:getStatus"),
      getNowPlaying: () => call("player:getStatus"),
    },
    music: {
      searchOnline: (options: AnyRecord) => call("search:online", options),
      searchLibrary: async (query: string, limit = 20) => {
        const result = await call<AnyRecord>("search:local", query, { limit });
        return result ?? { total: 0, tracks: [] };
      },
    },
    api: { call: (...args: unknown[]) => call("apis:call", ...args) },
    notify: async (message: string) => {
      await call("system:notify", { title: entry.info?.manifest?.name ?? entry.id, body: message });
    },
    onSettingChange: () => undefined,
  };
  return api;
};

/** 广播插件状态给 UI */
const notifyStatus = (entry: RuntimeEntry): void => {
  const info = buildInfo(entry);
  statusListeners.forEach((listener) => {
    try {
      listener(info);
    } catch (error) {
      console.warn("[plugin] 状态回调失败", error);
    }
  });
};

/** 组装 PluginInfo */
const buildInfo = (entry: RuntimeEntry): AnyRecord => ({
  ...entry.info,
  status: entry.error
    ? { state: "error", error: { code: "LOAD_FAILED", message: entry.error } }
    : entry.ready
      ? {
          state: "ready",
          sources: entry.sources,
          settings: entry.settings,
          menus: entry.menus,
          controls: false,
          events: [],
        }
      : { state: "loading" },
});

// ---------------------------------------------------------------------------
// 脚本装载
// ---------------------------------------------------------------------------

/** 在函数沙箱里执行脚本 */
const execute = (entry: RuntimeEntry): void => {
  const lx = createLx(entry);
  const delegate = {
    lx,
    console: entry.api.log,
    setTimeout,
    clearTimeout,
    setInterval,
    clearInterval,
    fetch: (...args: Parameters<typeof fetch>) => fetch(...args),
    URL,
    URLSearchParams,
    TextEncoder,
    TextDecoder,
    atob,
    btoa,
    crypto,
    Promise,
    Math,
    Date,
    JSON,
    Array,
    Object,
    String,
    Number,
    Boolean,
    RegExp,
    Error,
  };
  const sandbox = { ...delegate, globalThis: delegate, window: delegate };
  const names = Object.keys(sandbox);
  try {
    // 脚本按 LX 约定读取全局 lx，这里同时提供 lx 与 globalThis.lx
    const fn = new Function(...names, `"use strict";\n${entry.script}\n`);
    fn(...names.map((name) => (sandbox as AnyRecord)[name]));
    if (!entry.ready && Object.keys(entry.sources).length === 0) {
      entry.ready = true;
    }
    notifyStatus(entry);
  } catch (error) {
    entry.error = error instanceof Error ? error.message : String(error);
    console.error(`[plugin:${entry.id}] 执行失败`, error);
    notifyStatus(entry);
  }
};

/** 拉起单个插件 */
const bootEntry = async (info: AnyRecord): Promise<RuntimeEntry | null> => {
  const id = info?.manifest?.id as string | undefined;
  if (!id) return null;
  if (info.enabled === false) {
    const disabled: RuntimeEntry = {
      id,
      info,
      script: "",
      api: null as unknown as HostApi,
      sources: {},
      settings: [],
      menus: [],
      handlers: new Map(),
      ready: false,
    };
    registry.set(id, disabled);
    return disabled;
  }
  const existing = registry.get(id);
  if (existing?.ready && existing.script) return existing;

  const script = await call<string | null>("plugin:source", id).catch(() => null);
  if (!script) {
    const failed: RuntimeEntry = {
      id,
      info,
      script: "",
      api: null as unknown as HostApi,
      sources: {},
      settings: [],
      menus: [],
      handlers: new Map(),
      ready: false,
      error: "读取插件源码失败",
    };
    registry.set(id, failed);
    notifyStatus(failed);
    return failed;
  }

  const entry: RuntimeEntry = {
    id,
    info,
    script,
    api: null as unknown as HostApi,
    sources: {},
    settings: [],
    menus: [],
    handlers: new Map(),
    ready: false,
  };
  entry.api = createHostApi(entry);
  registry.set(id, entry);
  execute(entry);
  if (!entry.error) {
    console.info(`[plugin] 已加载 ${id}，音源 ${Object.keys(entry.sources).join(",") || "无"}`);
  }
  return entry;
};

/** 初始化：载入全部已安装插件 */
export const initPluginRuntime = async (): Promise<void> => {
  const list = await call<AnyRecord[]>("plugin:list").catch(() => []);
  console.info(`[plugin] 已安装 ${(list ?? []).length} 个插件`);
  await Promise.all((list ?? []).map((info) => bootEntry(info)));
};

/** 合并原生状态与本地执行后的状态 */
export const listPlugins = async (): Promise<AnyRecord[]> => {
  const list = (await call<AnyRecord[]>("plugin:list").catch(() => [])) ?? [];
  for (const info of list) {
    const id = info?.manifest?.id;
    if (!id) continue;
    let entry = registry.get(id);
    if (!entry) entry = (await bootEntry(info)) ?? undefined;
    if (entry) entry.info = { ...entry.info, ...info };
  }
  return list.map((info) => {
    const entry = registry.get(info?.manifest?.id);
    return entry ? buildInfo(entry) : info;
  });
};

/** 订阅插件状态变化 */
export const onPluginStatus = (callback: (info: AnyRecord) => void): (() => void) => {
  statusListeners.add(callback);
  return () => statusListeners.delete(callback);
};

/** 重新加载指定插件 */
export const reloadPlugin = async (id: string): Promise<void> => {
  registry.delete(id);
  const list = (await call<AnyRecord[]>("plugin:list").catch(() => [])) ?? [];
  const info = list.find((item) => item?.manifest?.id === id);
  if (info) await bootEntry(info);
};

// ---------------------------------------------------------------------------
// 动作调用
// ---------------------------------------------------------------------------

/** 取一个可用的运行时 */
const requireEntry = (pluginId: string): RuntimeEntry => {
  const entry = registry.get(pluginId);
  if (!entry) throw new Error("插件未加载");
  if (entry.error) throw new Error(entry.error);
  if (!entry.ready) throw new Error("插件尚未就绪");
  return entry;
};

/** 调插件动作处理器 */
const invokeAction = async (
  entry: RuntimeEntry,
  action: string,
  payload: AnyRecord,
): Promise<AnyRecord> => {
  const handler = entry.handlers.get(action);
  if (!handler) throw new Error(`插件未实现 ${action}`);
  const result = await handler(payload);
  return (result ?? {}) as AnyRecord;
};

/** 搜索插件音源 */
export const searchPlugin = async (args: AnyRecord): Promise<AnyRecord> => {
  const { pluginId, source, keyword, page = 1, limit = 20 } = args ?? {};
  const entry = requireEntry(pluginId);
  const capability = entry.sources[source];
  if (!capability || !capability.actions.includes("musicSearch")) {
    throw new Error("该音源不支持搜索");
  }
  const result = await invokeAction(entry, "musicSearch", {
    source,
    keyword,
    page,
    limit,
  });
  const rawList = Array.isArray(result.list) ? result.list : [];
  const items = rawList
    .slice(0, limit)
    .filter((item: AnyRecord) => item && item.id && item.name)
    .map((item: AnyRecord) => ({
      id: `plugin:${[pluginId, source, item.id].map(encodeURIComponent).join(":")}`,
      source: "plugin",
      plugin: { pluginId, source, musicInfo: item },
      title: item.name,
      artists: item.singer ? [{ name: item.singer }] : [],
      album: item.album ? { name: item.album } : undefined,
      duration: item.durationMs ?? 0,
      cover: item.cover,
    }));
  const offset = (page - 1) * limit;
  const total = Number.isFinite(result.total) ? result.total : offset + items.length;
  const hasMore =
    typeof result.hasMore === "boolean"
      ? result.hasMore
      : Number.isFinite(result.total)
        ? page * limit < total
        : rawList.length >= limit;
  return { items, total, hasMore };
};

/** 解析播放地址 */
export const resolvePluginUrl = async (args: AnyRecord): Promise<AnyRecord> => {
  const { pluginId, source, quality, musicInfo } = args ?? {};
  const entry = requireEntry(pluginId);
  const result = await invokeAction(entry, "musicUrl", { source, quality, musicInfo });
  if (!result?.url) throw new Error("插件未返回播放地址");
  return { url: result.url, quality: result.quality ?? quality, expire: result.expire };
};

/** 触发插件菜单 */
export const invokePluginMenu = async (args: AnyRecord): Promise<AnyRecord> => {
  const { pluginId, menuId, track } = args ?? {};
  const entry = requireEntry(pluginId);
  try {
    const result = await invokeAction(entry, "menuClick", { menuId, track });
    return { ok: true, toast: result.toast, openUrl: result.openUrl, copyText: result.copyText };
  } catch (error) {
    return { ok: false, error: error instanceof Error ? error.message : String(error) };
  }
};

/** 用字符串相似度挑选候选（桌面端按时长门槛匹配，这里补一层名称校验） */
const pickCandidate = (list: AnyRecord[], track: AnyRecord): AnyRecord | null => {
  if (!Array.isArray(list) || list.length === 0) return null;
  const targetTitle = String(track?.title ?? "").toLowerCase();
  const targetArtist = String(track?.artists?.[0]?.name ?? "").toLowerCase();
  const targetDuration = Number(track?.duration ?? 0);
  let best: AnyRecord | null = null;
  let bestScore = -1;
  for (const item of list) {
    const title = String(item?.name ?? "").toLowerCase();
    const singer = String(item?.singer ?? "").toLowerCase();
    let score = 0;
    if (title && targetTitle && (title.includes(targetTitle) || targetTitle.includes(title))) {
      score += 3;
    }
    if (singer && targetArtist && (singer.includes(targetArtist) || targetArtist.includes(singer))) {
      score += 2;
    }
    if (targetDuration > 0 && item?.durationMs) {
      const delta = Math.abs(Number(item.durationMs) - targetDuration);
      if (delta <= 3000) score += 3;
      else if (delta <= 8000) score += 1;
    }
    if (score > bestScore) {
      bestScore = score;
      best = item;
    }
  }
  return bestScore > 0 ? best : null;
};

/** 匹配歌词 */
export const matchPluginLyric = async (args: AnyRecord): Promise<AnyRecord> => {
  const { pluginId, source, track } = args ?? {};
  const entry = requireEntry(pluginId);
  try {
    const searched = await invokeAction(entry, "musicSearch", {
      source,
      keyword: [track?.title, track?.artists?.[0]?.name].filter(Boolean).join(" "),
      page: 1,
      limit: 20,
    });
    const candidate = pickCandidate(searched.list ?? [], track ?? {});
    if (!candidate) return { ok: false };
    const data = await invokeAction(entry, "musicLyric", { source, musicInfo: candidate });
    if (!data?.lyric) return { ok: false };
    return { ok: true, data };
  } catch (error) {
    return { ok: false, error: error instanceof Error ? error.message : String(error) };
  }
};

/** 匹配封面 */
export const matchPluginCover = async (args: AnyRecord): Promise<AnyRecord> => {
  const { pluginId, source, track } = args ?? {};
  const entry = requireEntry(pluginId);
  try {
    const searched = await invokeAction(entry, "musicSearch", {
      source,
      keyword: [track?.title, track?.artists?.[0]?.name].filter(Boolean).join(" "),
      page: 1,
      limit: 20,
    });
    const candidate = pickCandidate(searched.list ?? [], track ?? {});
    if (!candidate) return { ok: false };
    const data = await invokeAction(entry, "musicPic", { source, musicInfo: candidate });
    if (!data?.url) return { ok: false };
    return { ok: true, data };
  } catch (error) {
    return { ok: false, error: error instanceof Error ? error.message : String(error) };
  }
};

/** 按插件列表顺序找第一个成功的结果 */
export const resolveWithPlugins = async (
  track: AnyRecord,
  quality: string,
): Promise<AnyRecord> => {
  const plugin = track?.plugin;
  if (!plugin) throw new Error("不是插件曲目");
  return resolvePluginUrl({
    pluginId: plugin.pluginId,
    source: plugin.source,
    quality,
    musicInfo: plugin.musicInfo,
  });
};
