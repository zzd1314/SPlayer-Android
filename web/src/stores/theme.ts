import type { ThemeMode, ThemeSource, AppearanceStyle, ImageBackgroundConfig } from "@/types/theme";
import {
  generatePalette,
  applyThemeToDOM,
  extractColorFromImageUrl,
  DEFAULT_PRIMARY,
  SOLID_PALETTE_LIGHT,
  SOLID_PALETTE_DARK,
} from "@/utils/color";

/** 主题模式循环顺序 */
const MODE_CYCLE: ThemeMode[] = ["light", "dark", "system"];

const defaultImageBackground: ImageBackgroundConfig = { src: "", blur: 0, dim: 0.4, scale: 1.2 };

export const useThemeStore = defineStore(
  "theme",
  () => {
    /** 主题模式 */
    const mode = ref<ThemeMode>("system");
    /** 颜色来源 */
    const source = ref<ThemeSource>("default");
    /** 自定义主色 HEX */
    const customColor = ref(DEFAULT_PRIMARY);
    /** 全局着色 */
    const globalTint = ref(false);
    /** 封面取色 HEX */
    const coverColor = ref<string | null>(null);
    /** 外观风格 */
    const appearanceStyle = ref<AppearanceStyle>("solid");
    /** 图片背景配置 */
    const imageBackground = reactive<ImageBackgroundConfig>({ ...defaultImageBackground });
    /** 从背景图提取的主色 */
    const imageBackgroundColor = ref<string | null>(null);

    /** 实际生效的风格 */
    const effectiveStyle = computed<AppearanceStyle>(() =>
      appearanceStyle.value === "image" && !imageBackground.src ? "solid" : appearanceStyle.value,
    );

    /** 浏览器 / WebView 的系统暗色偏好 */
    const preferredDark = usePreferredDark();
    /** 原生层上报的系统暗色状态（Android WebView 的 prefers-color-scheme 不可靠） */
    const nativeSystemDark = ref<boolean | null>(null);
    /** 系统暗色偏好：原生可用时以原生为准 */
    const systemDark = computed(() => nativeSystemDark.value ?? preferredDark.value);

    /** 当前是否为暗色 */
    const isDark = computed(() => {
      if (effectiveStyle.value === "image") return true;
      if (mode.value === "dark") return true;
      if (mode.value === "light") return false;
      return systemDark.value;
    });

    /** 当前使用的主色 HEX */
    const activeColor = computed(() => {
      if (source.value === "cover" && coverColor.value) return coverColor.value;
      if (source.value === "custom") return customColor.value;
      return DEFAULT_PRIMARY;
    });

    /** 实际生效的全局着色 */
    const effectiveGlobalTint = computed(() =>
      effectiveStyle.value === "image" ? true : globalTint.value,
    );
    /** 实际生效的封面颜色 */
    const trackedColorForCover = computed(() =>
      effectiveStyle.value === "image" ? imageBackgroundColor.value : coverColor.value,
    );
    /** 实际生效的主色 HEX */
    const effectiveColor = computed(() => {
      if (source.value === "cover" && trackedColorForCover.value) return trackedColorForCover.value;
      if (source.value === "custom") return customColor.value;
      return DEFAULT_PRIMARY;
    });

    /** 把明暗状态同步给原生状态栏 / 导航栏（图标深浅 + 窗口兜底底色） */
    const syncSystemBars = (): void => {
      const setSystemTheme = (window as any).api?.window?.setSystemTheme;
      if (typeof setSystemTheme !== "function") return;
      const surface = getComputedStyle(document.documentElement)
        .getPropertyValue("--s-surface")
        .trim()
        .split(/\s+/);
      const channels = surface.slice(0, 3).map((value) => Number(value));
      const background =
        channels.length === 3 && channels.every((value) => Number.isFinite(value))
          ? `#${channels
              .map((value) =>
                Math.min(255, Math.max(0, Math.round(value))).toString(16).padStart(2, "0"),
              )
              .join("")}`
          : isDark.value
            ? "#101014"
            : "#f6f6f6";
      Promise.resolve(setSystemTheme({ dark: isDark.value, background })).catch(() => undefined);
    };

    /** 应用主题到 DOM */
    const apply = (): void => {
      const useSolid =
        source.value === "solid" || (source.value === "cover" && !trackedColorForCover.value);
      const palette = useSolid
        ? isDark.value
          ? SOLID_PALETTE_DARK
          : SOLID_PALETTE_LIGHT
        : generatePalette(effectiveColor.value, isDark.value, effectiveGlobalTint.value);
      applyThemeToDOM(palette, coverColor.value, isDark.value);
      document.documentElement.dataset.appearanceStyle = effectiveStyle.value;
      syncSystemBars();
    };

    /** 循环切换主题模式 */
    const cycleMode = (): void => {
      const idx = MODE_CYCLE.indexOf(mode.value);
      mode.value = MODE_CYCLE[(idx + 1) % MODE_CYCLE.length];
    };

    /** 设置自定义主色 HEX */
    const setCustomColor = (hex: string): void => {
      customColor.value = hex;
      source.value = "custom";
    };

    /** 设置颜色来源 */
    const setSource = (newSource: ThemeSource): void => {
      source.value = newSource;
    };

    /** 恢复主题偏好和背景的默认状态 */
    const $reset = (): void => {
      mode.value = "system";
      source.value = "default";
      customColor.value = DEFAULT_PRIMARY;
      globalTint.value = false;
      appearanceStyle.value = "solid";
      Object.assign(imageBackground, defaultImageBackground);
      imageBackgroundColor.value = null;
    };

    /**
     * 重新提取背景图主色，忽略背景切换或重置前发起的请求
     * @param src - 当前背景图地址
     */
    const refreshImageColor = async (src: string): Promise<void> => {
      const color = src ? await extractColorFromImageUrl(src) : null;
      if (src === imageBackground.src) imageBackgroundColor.value = color;
    };

    /** 初始化 */
    const init = (): void => {
      if (typeof customColor.value !== "string" || !customColor.value.startsWith("#")) {
        customColor.value = DEFAULT_PRIMARY;
      }
      // Android WebView 无法可靠跟随系统明暗：向原生查询并订阅系统暗色变化
      const systemApi = (window as any).api?.system;
      if (typeof systemApi?.isSystemDark === "function") {
        systemApi
          .isSystemDark()
          .then((value: unknown) => {
            if (typeof value === "boolean") nativeSystemDark.value = value;
          })
          .catch(() => undefined);
        systemApi.onSystemDarkChange?.((dark: unknown) => {
          nativeSystemDark.value = dark === true || dark === "true";
        });
      }
      // 启动时若已有背景图
      if (imageBackground.src) void refreshImageColor(imageBackground.src);
      apply();
      // 监听背景图变化
      watch(
        () => imageBackground.src,
        (src) => {
          void refreshImageColor(src);
        },
      );
      // 影响渲染的值变化
      watch([isDark, effectiveColor, source, effectiveGlobalTint, coverColor, effectiveStyle], () =>
        apply(),
      );
    };

    return {
      mode,
      source,
      customColor,
      globalTint,
      coverColor,
      appearanceStyle,
      imageBackground,
      imageBackgroundColor,
      isDark,
      activeColor,
      effectiveStyle,
      cycleMode,
      setCustomColor,
      setSource,
      init,
      $reset,
    };
  },
  {
    persist: {
      storage: localStorage,
      pick: [
        "mode",
        "source",
        "customColor",
        "globalTint",
        "appearanceStyle",
        "imageBackground",
        "imageBackgroundColor",
      ],
    },
  },
);
