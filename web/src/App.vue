<script setup lang="ts">
import { useSettingsStore } from "@/stores/settings";
import { useThemeStore } from "@/stores/theme";
import { useDesktopLyricBridge } from "@/composables/useDesktopLyricBridge";

const settings = useSettingsStore();
const theme = useThemeStore();
useDesktopLyricBridge();

watchEffect(() => {
  document.documentElement.toggleAttribute("data-reduced-motion", settings.reducedMotion);
  const v = settings.appearance.fontFamily;
  const root = document.documentElement.style;
  if (v) root.setProperty("--user-font", `${v}, var(--app-font)`);
  else root.removeProperty("--user-font");
});

/** 手机系统栏跟随应用深浅主题，避免浅色界面顶着黑色状态栏 */
watch(
  () => theme.isDark,
  (dark) => {
    window.api?.window?.setSystemTheme?.({
      dark,
      background: dark ? "#101014" : "#f6f6f6",
    });
  },
  { immediate: true },
);
</script>

<template>
  <AppBackground />
  <RouterView />
</template>
