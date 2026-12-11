/**
 * 可视化 UI 布局覆盖
 *
 * 调节器把「页面 + 设备模式 + 元素选择器 + CSS 属性」保存为 JSON。
 * 这里在渲染层启动时把 JSON 编译成带页面/断点作用域的 CSS，
 * 让真机、浏览器预览和构建产物使用同一份样式。
 */
import bundledOverrides from "./ui-layout-overrides.json";

export type UiLayoutMode = "phone" | "tablet";

export interface UiLayoutOverride {
  /** 页面路由名，或 settings / player 两个浮层 */
  page: string;
  /** 手机断点或平板断点 */
  mode: UiLayoutMode;
  /** 元素 CSS 选择器，由调节器生成 */
  selector: string;
  /** 调节器里显示的名称 */
  label?: string;
  /** 只允许尺寸/位置/排版相关的安全 CSS */
  props: Record<string, string>;
}

interface UiLayoutFile {
  version?: number;
  updatedAt?: string;
  overrides?: UiLayoutOverride[];
}

const STORAGE_KEY = "splayer:ui-layout-overrides";
const STYLE_ID = "splayer-ui-layout-overrides";

/** 可写入的 CSS 属性白名单，避免 JSON 变成任意样式注入 */
const ALLOWED_PROPS = new Set([
  "width",
  "height",
  "translate",
  "padding",
  "margin",
  "gap",
  "font-size",
  "border-radius",
]);

/** 只接受 px 数值；translate 接受两个 px 数值 */
const CSS_VALUE = /^-?\d+(?:\.\d+)?px(?: -?\d+(?:\.\d+)?px)?$/;
const PAGE_KEY = /^[a-z0-9-]{1,48}$/;

const normalizeOverride = (value: unknown): UiLayoutOverride | null => {
  if (!value || typeof value !== "object") return null;
  const item = value as Partial<UiLayoutOverride>;
  const page = String(item.page ?? "").trim().toLowerCase();
  const mode = item.mode;
  const selector = String(item.selector ?? "").trim();

  if (!PAGE_KEY.test(page)) return null;
  if (mode !== "phone" && mode !== "tablet") return null;
  if (!selector || selector.length > 500) return null;
  // 选择器只允许普通 CSS 语法，不允许大括号/分号/@ 规则
  if (/[{};@<>]/.test(selector)) return null;

  const props: Record<string, string> = {};
  for (const [key, raw] of Object.entries(item.props ?? {})) {
    if (!ALLOWED_PROPS.has(key)) continue;
    if (typeof raw !== "string") continue;
    const normalized = raw.trim();
    if (!CSS_VALUE.test(normalized)) continue;
    props[key] = normalized;
  }
  if (Object.keys(props).length === 0) return null;

  return {
    page,
    mode,
    selector,
    label: typeof item.label === "string" ? item.label.slice(0, 80) : undefined,
    props,
  };
};

/** 把 JSON 文件或数组统一成去重后的覆盖列表 */
export const normalizeUiLayout = (value: unknown): UiLayoutOverride[] => {
  const list = Array.isArray(value)
    ? value
    : value && typeof value === "object" && Array.isArray((value as UiLayoutFile).overrides)
      ? (value as UiLayoutFile).overrides
      : [];

  const result: UiLayoutOverride[] = [];
  const seen = new Set<string>();
  for (const item of list) {
    const override = normalizeOverride(item);
    if (!override) continue;
    const key = `${override.page}|${override.mode}|${override.selector}`;
    if (seen.has(key)) continue;
    seen.add(key);
    result.push(override);
  }
  return result;
};

const readStorage = (): UiLayoutOverride[] | null => {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return null;
    return normalizeUiLayout(JSON.parse(raw));
  } catch {
    return null;
  }
};

const buildCss = (overrides: UiLayoutOverride[]): string => {
  const phoneRules: string[] = [];
  const tabletRules: string[] = [];

  for (const override of overrides) {
    const page = override.page;
    const scope =
      page === "settings" || page === "player"
        ? `html[data-ui-surface="${page}"]`
        : `html[data-ui-page="${page}"]`;
    const body = Object.entries(override.props)
      .map(([property, value]) => `${property}: ${value} !important;`)
      .join(" ");
    const rule = `${scope} ${override.selector} { ${body} }`;
    (override.mode === "phone" ? phoneRules : tabletRules).push(rule);
  }

  const blocks: string[] = [];
  if (phoneRules.length > 0) {
    blocks.push(`@media (max-width: 640px) {\n${phoneRules.join("\n")}\n}`);
  }
  if (tabletRules.length > 0) {
    blocks.push(`@media (min-width: 641px) {\n${tabletRules.join("\n")}\n}`);
  }
  return blocks.join("\n");
};

/** 立即应用样式；传入列表时用于调节器实时预览 */
export const applyUiLayout = (overrides?: UiLayoutOverride[]): void => {
  const list = overrides ?? readStorage() ?? normalizeUiLayout(bundledOverrides);
  const css = buildCss(list);
  let style = document.getElementById(STYLE_ID) as HTMLStyleElement | null;
  if (!style) {
    style = document.createElement("style");
    style.id = STYLE_ID;
    document.head.appendChild(style);
  }
  style.textContent = css;
  // 保证覆盖规则排在应用现有样式之后
  if (style.parentNode !== document.head || style.nextSibling) {
    document.head.appendChild(style);
  }
};

/** 渲染层启动时调用一次；同时监听调节器写入的 localStorage */
export const installUiLayout = (): void => {
  applyUiLayout();
  if (!window.__splayerUiLayoutInstalled) {
    window.__splayerUiLayoutInstalled = true;
    window.addEventListener("storage", (event) => {
      if (event.key === STORAGE_KEY) applyUiLayout();
    });
  }
  window.__splayerApplyUiLayout = () => applyUiLayout();
};

declare global {
  interface Window {
    __splayerApplyUiLayout?: () => void;
    __splayerUiLayoutInstalled?: boolean;
  }
}
