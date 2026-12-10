import "virtual:uno.css";
import "@/styles/global.css";

import piniaPersistedstate from "pinia-plugin-persistedstate";
import App from "./App.vue";
import router from "./router";
import i18n from "./i18n";

import { useThemeStore } from "./stores/theme";
import { useSettingsStore } from "./stores/settings";
import { useHotkeyStore } from "./stores/hotkey";
import { initPlayer, playFiles, restoreLastTrack } from "./core/player";
import { handleOrpheus } from "./services/orpheus";
import { installHotkeyManager } from "./core/hotkey/manager";
import { vRipple } from "./directives/ripple";

const pinia = createPinia();
pinia.use(piniaPersistedstate);

const app = createApp(App);
app.directive("ripple", vRipple);
app.use(pinia);
app.use(router);
app.use(i18n);

// 初始化主题
useThemeStore().init();

// 同步语言设置
watch(
  () => useSettingsStore().locale,
  (v) => {
    i18n.global.locale.value = v;
    window.api.system.setLocale(v);
  },
  { immediate: true },
);

/**
 * 启动播放服务并分发冷启动任务
 */
const bootstrapPlayback = async (): Promise<void> => {
  const pendingAudioFiles = await window.api.system.consumePendingAudioFiles();
  const pendingOrpheusUrl = await window.api.system.consumePendingProtocolUrl();

  if (pendingAudioFiles && pendingAudioFiles.length > 0) {
    await playFiles(pendingAudioFiles);
  } else if (pendingOrpheusUrl) {
    await handleOrpheus(pendingOrpheusUrl);
  } else {
    await restoreLastTrack();
  }
};

/** 挂载首屏并准备播放操作 */
export const mountApplication = async (): Promise<void> => {
  await router.isReady();
  app.mount("#app");
  await nextTick();
  await initPlayer();
};

/** 启动层退出后恢复播放和快捷键 */
export const startApplication = (): void => {
  void bootstrapPlayback().catch(console.error);
  useHotkeyStore()
    .init()
    .then(installHotkeyManager)
    .catch((err) => console.error("[hotkey] init failed", err));
};

// ---------------------------------------------------------------------------
// Android 返回键接入（移植新增，桌面端无此逻辑）
// 优先收起全屏播放器，其次退回上一页；返回 false 表示交还系统退出应用
// ---------------------------------------------------------------------------
import { useStatusStore } from "./stores/status";
import { setPlayerExpanded } from "./services/playerTransition";

declare global {
  interface Window {
    __splayerAndroidBack?: () => boolean;
  }
}

window.__splayerAndroidBack = (): boolean => {
  const status = useStatusStore();
  if (status.isPlayerExpanded) {
    setPlayerExpanded(false);
    return true;
  }
  // 弹窗 / 抽屉优先：reka-ui 的 Dialog 监听 Escape，返回键等同关闭当前浮层
  if (document.querySelector("[data-dialog-content], [data-drawer-content]")) {
    document.dispatchEvent(
      new KeyboardEvent("keydown", { key: "Escape", code: "Escape", bubbles: true }),
    );
    return true;
  }
  const route = router.currentRoute.value;
  if (route.path !== "/" && window.history.length > 1) {
    router.back();
    return true;
  }
  return false;
};
