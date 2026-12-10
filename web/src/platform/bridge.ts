/**
 * Android 原生桥接
 *
 * 渲染层沿用上游 Electron 版的 window.api 契约，这里把每个方法映射为一条
 * 与 electron/main/ipc/* 同名的通道，由 Kotlin 侧 BridgeRouter 处理。
 * 通道名保持一一对应，便于与桌面端实现逐条比对。
 */

/** 原生注入对象（WebView addJavascriptInterface） */
interface SPlayerAndroidBridge {
  /** 投递一次调用，结果通过 __splayerNativeResolve 回传 */
  invoke(requestId: string, channel: string, payload: string): void;
  /** 原生平台信息（JSON） */
  info(): string;
}

interface NativeResult {
  ok: boolean;
  data?: unknown;
  error?: string;
}

declare global {
  interface Window {
    SPlayerAndroid?: SPlayerAndroidBridge;
    __splayerNativeResolve?: (requestId: string, json: string) => void;
    __splayerNativeEmit?: (channel: string, json: string) => void;
    __splayerAndroidReady?: boolean;
    electron?: unknown;
  }
}

/** 事件监听表 */
const listeners = new Map<string, Set<(data: unknown) => void>>();

/** 订阅原生推送 */
const subscribe = <T>(channel: string, callback: (data: T) => void): (() => void) => {
  let set = listeners.get(channel);
  if (!set) {
    set = new Set();
    listeners.set(channel, set);
  }
  set.add(callback as (data: unknown) => void);
  return () => {
    set?.delete(callback as (data: unknown) => void);
  };
};

/** 清空通道上的全部监听（对应上游 removeAllListeners 语义） */
const clearChannel = (channel: string): void => {
  listeners.delete(channel);
};

if (typeof window !== "undefined") {
  window.__splayerNativeResolve = (requestId: string, json: string): void => {
    const pending = pendingCalls.get(requestId);
    if (!pending) return;
    pendingCalls.delete(requestId);
    try {
      const result = JSON.parse(json) as NativeResult;
      if (result.ok) pending.resolve(result.data);
      else pending.reject(new Error(result.error || "native error"));
    } catch (error) {
      pending.reject(error instanceof Error ? error : new Error(String(error)));
    }
  };

  window.__splayerNativeEmit = (channel: string, json: string): void => {
    const set = listeners.get(channel);
    if (!set || set.size === 0) return;
    let payload: unknown = null;
    try {
      payload = json ? JSON.parse(json) : null;
    } catch {
      payload = json;
    }
    for (const callback of Array.from(set)) {
      try {
        callback(payload);
      } catch (error) {
        console.error(`[bridge] 事件处理失败 ${channel}`, error);
      }
    }
  };
}

/** 等待中的调用 */
const pendingCalls = new Map<
  string,
  { resolve: (value: unknown) => void; reject: (reason: unknown) => void }
>();

/** 请求序号 */
let sequence = 0;

/**
 * 调用原生通道
 * @param channel - 通道名，与 Electron IPC 同名
 * @param args - 位置参数，序列化为数组
 * @returns 原生返回值
 */
export const call = <T = unknown>(channel: string, ...args: unknown[]): Promise<T> => {
  const bridge = window.SPlayerAndroid;
  if (!bridge) return Promise.reject(new Error(`[bridge] 原生桥未就绪: ${channel}`));
  const requestId = `${Date.now().toString(36)}-${(sequence++).toString(36)}`;
  return new Promise<T>((resolve, reject) => {
    pendingCalls.set(requestId, { resolve: resolve as (value: unknown) => void, reject });
    try {
      bridge.invoke(requestId, channel, JSON.stringify(args));
    } catch (error) {
      pendingCalls.delete(requestId);
      reject(error);
    }
  });
};

/** 只发送不等待结果 */
export const send = (channel: string, ...args: unknown[]): void => {
  void call(channel, ...args).catch(() => undefined);
};

/** 原生平台信息 */
export const platformInfo = (): {
  platform: string;
  installType: string;
  osType: string;
  arch: string;
  release: string;
  appVersion: string;
} => {
  const fallback = {
    platform: "android",
    installType: "apk",
    osType: "Android",
    arch: "arm64",
    release: "",
    appVersion: "1.2.1",
  };
  try {
    const raw = window.SPlayerAndroid?.info();
    return raw ? { ...fallback, ...JSON.parse(raw) } : fallback;
  } catch {
    return fallback;
  }
};

export { subscribe, clearChannel };
