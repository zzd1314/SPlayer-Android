/**
 * 简体 / 繁体转换（渲染层本地实现）
 *
 * 桌面端由 Rust 原生模块 `@splayer/opencc` 提供，安卓无法加载 Node 原生扩展，
 * 这里用纯 JS 的 opencc-js 复刻同一组转换模式，词库与 OpenCC 一致。
 */
import * as OpenCC from "opencc-js";

type Locale = Parameters<typeof OpenCC.Converter>[0]["from"];

/** 上游 CjkTransformMode 到 opencc-js 语言方向的映射 */
const MODES: Record<string, [Locale, Locale]> = {
  s2t: ["cn", "t"],
  t2s: ["t", "cn"],
  s2tw: ["cn", "tw"],
  tw2s: ["tw", "cn"],
  s2hk: ["cn", "hk"],
  hk2s: ["hk", "cn"],
  s2twp: ["cn", "twp"],
  tw2sp: ["twp", "cn"],
  t2tw: ["t", "tw"],
  tw2t: ["tw", "t"],
  t2hk: ["t", "hk"],
  hk2t: ["hk", "t"],
  jp2t: ["jp", "t"],
  t2jp: ["t", "jp"],
};

const cache = new Map<string, (text: string) => string>();

const getConverter = (mode: string): ((text: string) => string) | null => {
  const pair = MODES[mode];
  if (!pair) return null;
  const key = pair.join(">");
  let converter = cache.get(key);
  if (!converter) {
    converter = OpenCC.Converter({ from: pair[0], to: pair[1] });
    cache.set(key, converter);
  }
  return converter;
};

/** 单条转换；none / 未知模式原样返回 */
export const convertText = (text: string, mode: string): string => {
  if (!text || !mode || mode === "none") return text;
  const converter = getConverter(mode);
  if (!converter) return text;
  try {
    return converter(text);
  } catch {
    return text;
  }
};

/** 批量转换 */
export const convertTexts = (texts: string[], mode: string): string[] => {
  if (!Array.isArray(texts)) return [];
  if (!mode || mode === "none") return texts;
  const converter = getConverter(mode);
  if (!converter) return texts;
  return texts.map((text) => {
    try {
      return typeof text === "string" ? converter(text) : text;
    } catch {
      return text;
    }
  });
};
