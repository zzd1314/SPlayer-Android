<script setup lang="ts">
import { useStatusStore } from "@/stores/status";
import { useMediaStore } from "@/stores/media";
import { useSettingsStore } from "@/stores/settings";
import { useSettingsDialog } from "@/settings/useSettingsDialog";
import type { Track } from "@shared/types/player";
import { useOrpheusProtocol } from "@/composables/useOrpheusProtocol";
import { useExternalFileHandler } from "@/composables/useExternalFileHandler";
import { useResponsiveLayout } from "@/composables/useResponsiveLayout";
import MobileTabBar from "@/components/layout/MobileTabBar.vue";
import { useMediaQuery } from "@vueuse/core";
import { coverTransitionActive, installCoverTransitions } from "@/services/coverTransition";
import {
  fullPlayerReady,
  playerTransitionActive,
  cancelPlayerTransition,
} from "@/services/playerTransition";

const route = useRoute();
const router = useRouter();
const status = useStatusStore();
const settings = useSettingsStore();
const media = useMediaStore();
const settingsDialog = useSettingsDialog();
const { sidebarCollapsed } = useResponsiveLayout();
/** 手机外壳：隐藏侧栏，底部一级导航 */
const isMobile = useMediaQuery("(max-width: 640px)");

/** 把手机断点交给 CSS，供全局移动端设计系统使用 */
watchEffect(() => {
  document.documentElement.toggleAttribute("data-mobile-ui", isMobile.value);
});

// 接入 orpheus 协议唤起与外部音频文件播放
useOrpheusProtocol();
useExternalFileHandler();

/** 有歌曲信息时显示播放栏 */
const showPlayerBar = computed(() => !!media.track);
const { isPlayerExpanded } = storeToRefs(status);

/** 可视化调节器需要知道当前页面与浮层，保存对应的样式分组 */
const uiSurface = computed<"page" | "settings" | "player">(() => {
  if (settingsDialog.open.value) return "settings";
  if (isPlayerExpanded.value) return "player";
  return "page";
});
watchEffect(() => {
  const root = document.documentElement;
  root.dataset.uiPage = String(route.name ?? "home");
  root.dataset.uiSurface = uiSurface.value;
});

/** 播放页展开状态同步与懒加载 */
const FullPlayer = defineAsyncComponent(() => import("@/components/player/FullPlayer/index.vue"));
const fullPlayerLoaded = ref(isPlayerExpanded.value);
watch(
  isPlayerExpanded,
  (expanded) => {
    if (expanded) fullPlayerLoaded.value = true;
    window.api.window.setPlayerExpanded(expanded);
  },
  { immediate: true },
);

const { appearance } = settings;

/**
 * 调节器预览用演示曲：浏览器没有真实媒体库时，让迷你播放条和全屏播放器
 * 也能进入可编辑状态。仅通过 ?ui-tuner=1 或调节器按钮触发。
 */
const demoTrack: Track = {
  id: "ui-tuner-demo",
  source: "local",
  title: "UI 调节器演示曲",
  artists: [{ name: "SPlayer" }],
  album: { name: "界面预览" },
  duration: 245_000,
  cover: "./images/song.jpg",
  quality: {
    sampleRate: 44_100,
    channels: 2,
    bitsPerSample: 16,
    bitRate: 320,
    codec: "mp3",
  },
};

const loadDemoTrack = (): void => {
  media.setTrack(demoTrack);
  media.detail = { quality: demoTrack.quality!, externalLyrics: [] };
  status.duration = demoTrack.duration;
  status.position = 42_000;
  status.state = "paused";
  status.trackLoading = false;
};

/** 供 public/ui-tuner.html 调用的同源命令 */
window.__splayerTuner = {
  openSettings: () => settingsDialog.show(),
  closeSettings: () => settingsDialog.hide(),
  expandPlayer: () => {
    status.isPlayerExpanded = true;
  },
  collapsePlayer: () => {
    status.isPlayerExpanded = false;
  },
  demo: loadDemoTrack,
  go: (path: string) => {
    void router.push(path);
  },
};

onMounted(() => {
  if (new URLSearchParams(window.location.search).has("ui-tuner")) loadDemoTrack();
});

declare global {
  interface Window {
    __splayerTuner?: {
      openSettings: () => void;
      closeSettings: () => void;
      expandPlayer: () => void;
      collapsePlayer: () => void;
      demo: () => void;
      go: (path: string) => void;
    };
  }
}

/** 路由切换动效 */
const routeTransitionName = computed(() => {
  const transition = appearance.routeTransition;
  return transition === "none" ? "" : `route-${transition}`;
});

/** 详情按路径和服务器隔离实例，列表沿用父路由缓存 */
const routeKey = computed(() => {
  const hasParam = route.matched.some((m) => m.path.includes(":"));
  return hasParam
    ? `${route.path}:${route.query.serverId ?? ""}`
    : (route.matched[1]?.path ?? route.path);
});

/** 需要受控缓存的页面组件白名单 */
const cachedViews = [
  "Home",
  "Library",
  "Liked",
  "History",
  "Download",
  "Daily",
  "Favorites",
  "Cloud",
  "LocalList",
  "Folders",
  "SearchPage",
  "Stats",
  "StreamingIndex",
];

const mainContainerRef = shallowRef<HTMLElement | null>(null);
const mainScrollMap = new Map<string, number>();

// 路由离开前记录滚动位置
watch(
  () => route.fullPath,
  (_newPath, oldPath) => {
    if (oldPath && mainContainerRef.value) {
      mainScrollMap.set(oldPath, mainContainerRef.value.scrollTop);
      if (mainScrollMap.size > 10) {
        mainScrollMap.delete(mainScrollMap.keys().next().value!);
      }
    }
  },
);

/** 路由切换完成后恢复主内容区滚动位置 */
const handleAfterEnter = (): void => {
  if (!mainContainerRef.value) return;
  const saved = mainScrollMap.get(route.fullPath) ?? 0;
  mainContainerRef.value.scrollTop = saved;
};

let disposeCoverTransitions: (() => void) | undefined;
watch(
  () => appearance.seamlessTransition && !settings.reducedMotion,
  (enabled) => {
    if (!enabled) cancelPlayerTransition();
    disposeCoverTransitions?.();
    disposeCoverTransitions = enabled
      ? installCoverTransitions(router, () => mainContainerRef.value, handleAfterEnter)
      : undefined;
  },
  { immediate: true },
);
onBeforeUnmount(() => {
  window.api.window.setPlayerExpanded(false);
  disposeCoverTransitions?.();
  cancelPlayerTransition();
  fullPlayerReady.value = false;
  delete document.documentElement.dataset.uiPage;
  delete document.documentElement.dataset.uiSurface;
  delete window.__splayerTuner;
});

/** 侧边栏样式 */
const sidebarClass = computed(() => {
  const classes: string[] = [];
  if (appearance.layoutMode === "floating") {
    classes.push("ml-3 mt-3 mb-3 rounded-xl border border-solid border-primary/10");
  } else {
    classes.push("border-r border-r-solid border-r-primary/10");
    if (showPlayerBar.value && appearance.layoutMode === "default") classes.push("mb-20");
  }
  return classes.join(" ");
});

/** 主界面底部边距 */
const mainMarginClass = computed(() =>
  showPlayerBar.value && appearance.layoutMode !== "floating" ? "mb-20" : "",
);

/** 外层播放条样式 */
const playerBarWrapperClass = computed(() => {
  const base = "fixed bottom-0 z-50 transition-[left] duration-300 pointer-events-none";
  const collapsed = sidebarCollapsed.value;
  switch (appearance.layoutMode) {
    case "sidebar-full":
      return `${base} ${collapsed ? "left-16" : "left-60"} right-0`;
    case "floating":
      return `${base} ${collapsed ? "left-[76px]" : "left-[252px]"} right-0 px-4 pb-6`;
    default:
      return `${base} left-0 right-0`;
  }
});

/** 内层播放条样式 */
const playerBarInnerClass = computed(() => {
  // 禁用底部播放栏交互
  const base = isPlayerExpanded.value ? "pointer-events-none" : "pointer-events-auto";
  switch (appearance.layoutMode) {
    case "floating":
      return `${base} mx-auto max-w-4xl glass-panel rounded-full shadow-xl border border-solid border-primary/10`;
    default:
      return `${base} h-20 bg-surface-panel border-t border-t-solid border-t-primary/10`;
  }
});
</script>

<template>
  <!-- 主界面 -->
  <div
    class="player-shell h-screen flex overflow-hidden bg-app text-on-surface transition-[transform,opacity] duration-360 ease-[cubic-bezier(0.25,1,0.35,1)] origin-center"
    :class="[
      isPlayerExpanded && fullPlayerReady ? 'scale-95 opacity-0 pointer-events-none' : '',
      isMobile ? 'mobile-shell' : '',
      isMobile && showPlayerBar ? 'mobile-has-player-bar' : '',
    ]"
    :style="playerTransitionActive ? { transition: 'none' } : undefined"
  >
    <!-- 侧边栏（手机由底部导航与抽屉替代） -->
    <aside
      v-if="!isMobile"
      class="shrink-0 bg-surface-panel overflow-y-auto z-10 transition-[width,margin] duration-300"
      :class="[sidebarCollapsed ? 'w-16' : 'w-60', sidebarClass]"
    >
      <SideBar />
    </aside>

    <!-- 右侧主区域 -->
    <div class="flex-1 flex flex-col min-w-0 min-h-0" :class="mainMarginClass">
      <!-- 顶部导航 -->
      <header class="h-16 shrink-0 flex items-center px-3" data-ui="top-bar">
        <NavHeader />
      </header>

      <!-- 主内容区 -->
      <main
        ref="mainContainerRef"
        class="flex-1 overflow-y-auto overflow-x-hidden"
        :class="{ 'mobile-main-content': isMobile }"
      >
        <RouterView v-slot="{ Component }">
          <Transition
            :name="routeTransitionName"
            :css="!coverTransitionActive"
            :mode="coverTransitionActive ? undefined : 'out-in'"
            @after-enter="handleAfterEnter"
          >
            <KeepAlive :max="10" :include="cachedViews">
              <component :is="Component" :key="routeKey" />
            </KeepAlive>
          </Transition>
        </RouterView>
      </main>
    </div>
  </div>

  <!-- 底部播放栏 -->
  <Transition
    enter-active-class="transition-transform duration-300 ease-out"
    leave-active-class="transition-transform duration-300 ease-in"
    enter-from-class="translate-y-full"
    leave-to-class="translate-y-full"
  >
    <div
      v-if="showPlayerBar"
      :class="[playerBarWrapperClass, { 'mobile-player-bar': isMobile }]"
      data-ui="player-bar"
    >
      <footer
        :class="[playerBarInnerClass, { 'mobile-player-inner': isMobile }]"
        data-ui="player-bar-inner"
      >
        <PlayerBar />
      </footer>
    </div>
  </Transition>

  <!-- 手机底部一级导航，展开播放页时隐藏 -->
  <MobileTabBar v-if="isMobile && !isPlayerExpanded" />

  <!-- Toast -->
  <SToast :max="1" />
  <!-- 性能监视器 -->
  <SPerformanceMonitor v-if="appearance.showPerformanceMonitor" />
  <!-- Dialog -->
  <SDialogProvider />
  <!-- 全屏播放器 -->
  <FullPlayer v-if="fullPlayerLoaded" @vue:mounted="fullPlayerReady = true" />
  <!-- 全局设置 -->
  <SettingsDialog />
  <!-- 更新弹窗 -->
  <UpdateDialog />
  <!-- 评论弹窗 -->
  <MusicCommentsDialog />
  <!-- 输出信息弹窗 -->
  <AudioInfoDialog />
</template>
