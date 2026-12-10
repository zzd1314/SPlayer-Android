/**
 * 当前歌词引擎的全局引用
 *
 * 歌词容器与手机播放器分别位于不同的异步 chunk，模块级变量在拆包后
 * 可能各自持有一份，导致父组件读不到子组件登记的引擎。这里统一挂到
 * window 上，保证所有 chunk 共享同一个入口。
 */

export interface LyricEngineHandle {
  setCurrentTime: (time: number, isSeeking?: boolean) => void;
  freeze: () => void;
  resume: () => void;
}

const ENGINE_KEY = "__splayerLyricEngine";

/** 登记当前歌词引擎；传 null 表示注销 */
export const setActiveLyricEngine = (engine: LyricEngineHandle | null): void => {
  (window as unknown as Record<string, unknown>)[ENGINE_KEY] = engine;
};

/** 获取当前歌词引擎 */
export const getActiveLyricEngine = (): LyricEngineHandle | null => {
  const engine = (window as unknown as Record<string, unknown>)[ENGINE_KEY];
  return (engine as LyricEngineHandle | undefined) ?? null;
};
