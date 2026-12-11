/**
 * 可视化 UI 布局覆盖
 *
 * 调节器把「页面 + 设备模式 + 元素选择器 + CSS 属性」保存为 JSON。
 * 这里在渲染层启动时把 JSON 编译成带页面/断点作用域的 CSS，
 * 让真机、浏览器预览和构建产物使用同一份样式。
 *
 * 额外支持两类布局操作：
 * - hidden：把现有元素从当前页面隐藏（视觉上删除，可在调节器里恢复）
 * - custom：在页面上叠加一个轻量自定义组件（文本 / 按钮 / 卡片）
 */
import bundledOverrides from "./ui-layout-overrides.json";

export type UiLayoutMode = "phone" | "tablet";
export type UiCustomKind = "text" | "button" | "card";
export type UiCustomAction = "none" | "home" | "search" | "library" | "favorites" | "history";

export interface UiCustomComponent {
  /** 稳定 id，只用于生成 [data-ui-custom-id="..."] 选择器 */
  id: string;
  kind: UiCustomKind;
  text: string;
  action?: UiCustomAction;
}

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
  /** 视觉删除；保留覆盖记录，方便在调节器里恢复 */
  hidden?: boolean;
  /** 追加到页面上的自定义组件 */
  custom?: UiCustomComponent;
}

interface UiLayoutFile {
  version?: number;
  updatedAt?: string;
  overrides?: UiLayoutOverride[];
}

const STORAGE_KEY = "splayer:ui-layout-overrides";
const STYLE_ID = "splayer-ui-layout-overrides";
const CUSTOM_LAYER_ID = "splayer-ui-components";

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
const CUSTOM_ID = /^[a-z0-9-]{1,40}$/;

const CUSTOM_KINDS = new Set<UiCustomKind>(["text", "button", "card"]);
const CUSTOM_ACTIONS = new Set<UiCustomAction>([
  "none",
  "home",
  "search",
  "library",
  "favorites",
  "history",
]);

/** 自定义组件的路由动作 */
const CUSTOM_PATHS: Record<string, string> = {
  home: "/",
  search: "/search",
  library: "/library",
  favorites: "/favorites",
  history: "/history",
};

const normalizeCustom = (value: unknown): UiCustomComponent | null => {
  if (!value || typeof value !== "object") return null;
  const item = value as Partial<UiCustomComponent>;
  const id = String(item.id ?? "").trim();
  const kind = item.kind;
  const text = String(item.text ?? "").trim();
  const action = String(item.action ?? "none").trim() as UiCustomAction;

  if (!CUSTOM_ID.test(id)) return null;
  if (!CUSTOM_KINDS.has(kind as UiCustomKind)) return null;
  if (!text || text.length > 80) return null;

  return {
    id,
    kind: kind as UiCustomKind,
    text,
    action: CUSTOM_ACTIONS.has(action) ? action : "none",
  };
};

const normalizeOverride = (value: unknown): UiLayoutOverride | null => {
  if (!value || typeof value !== "object") return null;
  const item = value as Partial<UiLayoutOverride>;
  const page = String(item.page ?? "").trim().toLowerCase();
  const mode = item.mode;
  const custom = normalizeCustom(item.custom);
  const selector = custom
    ? `[data-ui-custom-id="${custom.id}"]`
    : String(item.selector ?? "").trim();

  if (!PAGE_KEY.test(page)) return null;
  if (mode !== "phone" && mode !== "tablet") return null;
  if (!selector || selector.length > 500) return null;
  // 选择器只允许普通 CSS 语法；`>` 是调节器生成路径时的子代组合符，必须放行
  if (/[{};@<]/.test(selector)) return null;

  const props: Record<string, string> = {};
  for (const [key, raw] of Object.entries(item.props ?? {})) {
    if (!ALLOWED_PROPS.has(key)) continue;
    if (typeof raw !== "string") continue;
    const normalized = raw.trim();
    if (!CSS_VALUE.test(normalized)) continue;
    props[key] = normalized;
  }

  const hidden = item.hidden === true;
  if (Object.keys(props).length === 0 && !custom && !hidden) return null;

  return {
    page,
    mode,
    selector,
    label: typeof item.label === "string" ? item.label.slice(0, 80) : undefined,
    props,
    hidden: hidden || undefined,
    custom: custom ?? undefined,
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

/**
 * 自定义组件的底座样式。
 * display:none 是默认状态，页面/断点匹配的规则会把它改成 flex。
 */
const CUSTOM_BASE_CSS = `
#${CUSTOM_LAYER_ID} {
  position: fixed;
  inset: 0;
  z-index: 2147482000;
  pointer-events: none;
  overflow: visible;
}
#${CUSTOM_LAYER_ID} .splayer-ui-custom {
  position: fixed;
  left: 0;
  top: 0;
  display: none;
  box-sizing: border-box;
  align-items: center;
  justify-content: center;
  overflow: hidden;
  padding: 0;
  border: 1px solid transparent;
  font: inherit;
  line-height: 1.2;
  text-align: center;
  white-space: nowrap;
  color: inherit;
}
#${CUSTOM_LAYER_ID} .splayer-ui-custom[data-kind="button"] {
  pointer-events: auto;
  cursor: pointer;
  background: rgba(254, 121, 113, 0.16);
  border-color: rgba(254, 121, 113, 0.55);
}
#${CUSTOM_LAYER_ID} .splayer-ui-custom[data-kind="card"] {
  background: rgba(255, 255, 255, 0.06);
  border-color: rgba(255, 255, 255, 0.1);
}
#${CUSTOM_LAYER_ID} .splayer-ui-custom[data-kind="text"] {
  background: transparent;
}
#${CUSTOM_LAYER_ID} .splayer-ui-custom:not([data-action="none"]) {
  pointer-events: auto;
  cursor: pointer;
}
html[data-ui-tuner="1"] #${CUSTOM_LAYER_ID} .splayer-ui-custom {
  pointer-events: auto;
}
`.trim();

const buildCss = (overrides: UiLayoutOverride[]): string => {
  const phoneRules: string[] = [];
  const tabletRules: string[] = [];

  for (const override of overrides) {
    const page = override.page;
    const scope =
      page === "settings" || page === "player"
        ? `html[data-ui-surface="${page}"]`
        : `html[data-ui-page="${page}"]`;
    const bodyParts = Object.entries(override.props).map(
      ([property, value]) => `${property}: ${value} !important;`,
    );
    if (override.custom && !override.hidden) bodyParts.push("display: flex !important;");
    if (override.hidden) bodyParts.push("display: none !important;");
    if (bodyParts.length === 0) continue;

    const rule = `${scope} ${override.selector} { ${bodyParts.join(" ")} }`;
    (override.mode === "phone" ? phoneRules : tabletRules).push(rule);
  }

  const blocks: string[] = [CUSTOM_BASE_CSS];
  if (phoneRules.length > 0) {
    blocks.push(`@media (max-width: 640px) {\n${phoneRules.join("\n")}\n}`);
  }
  if (tabletRules.length > 0) {
    blocks.push(`@media (min-width: 641px) {\n${tabletRules.join("\n")}\n}`);
  }
  return blocks.join("\n");
};

const handleCustomClick = (event: MouseEvent): void => {
  const target = event.target;
  if (!(target instanceof Element)) return;
  const element = target.closest<HTMLElement>(`[data-ui-custom-id]`);
  if (!element) return;
  const action = element.dataset.action ?? "none";
  const path = CUSTOM_PATHS[action];
  if (!path) return;
  event.preventDefault();
  event.stopPropagation();
  window.location.hash = `#${path}`;
};

/**
 * 把 JSON 里的 custom 条目渲染成一个独立 fixed 图层。
 * 图层不参与 Vue 的 DOM diff，因此路由切换、列表重渲染都不会把它冲掉。
 */
const renderCustomComponents = (overrides: UiLayoutOverride[]): void => {
  if (!document.body) return;

  let layer = document.getElementById(CUSTOM_LAYER_ID);
  if (!layer) {
    layer = document.createElement("div");
    layer.id = CUSTOM_LAYER_ID;
    layer.addEventListener("click", handleCustomClick);
    document.body.appendChild(layer);
  }

  const wanted = new Map<string, UiLayoutOverride>();
  for (const override of overrides) {
    if (override.custom && !override.hidden) wanted.set(override.custom.id, override);
  }

  for (const child of Array.from(layer.children)) {
    const id = (child as HTMLElement).dataset.uiCustomId;
    if (!id || !wanted.has(id)) child.remove();
  }

  for (const [id, override] of wanted) {
    const custom = override.custom;
    if (!custom) continue;
    const tagName = custom.kind === "button" ? "BUTTON" : "DIV";
    let element = layer.querySelector<HTMLElement>(`[data-ui-custom-id="${id}"]`);

    if (!element || element.tagName !== tagName) {
      element?.remove();
      element = document.createElement(tagName.toLowerCase());
      element.dataset.uiCustomId = id;
      if (custom.kind === "button") {
        (element as HTMLButtonElement).type = "button";
      }
      layer.appendChild(element);
    }

    element.className = "splayer-ui-custom";
    element.dataset.kind = custom.kind;
    element.dataset.action = custom.action ?? "none";
    element.textContent = custom.text;
    element.setAttribute("aria-label", custom.text);
  }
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
  renderCustomComponents(list);
};

/** 渲染层启动时调用一次；同时监听调节器写入的 localStorage */
export const installUiLayout = (): void => {
  if (new URLSearchParams(window.location.search).has("ui-tuner")) {
    document.documentElement.dataset.uiTuner = "1";
  }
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
