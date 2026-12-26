<script setup lang="ts">
import type { PlayerLayout } from "@/types/settings";
import { useSettingsStore } from "@/stores/settings";
import { useWindowControls } from "@/composables/useWindowControls";
import { useFullPlayer } from "../context";
import IconLucideCheck from "~icons/lucide/check";

/** 可快速切换的播放器布局 */
const LAYOUT_OPTIONS: { value: PlayerLayout; labelKey: string }[] = [
  { value: "classic", labelKey: "settings.playerLayout.classic" },
  { value: "fullCover", labelKey: "settings.playerLayout.fullCover" },
  { value: "fullLyric", labelKey: "settings.playerLayout.fullLyric" },
  { value: "apple", labelKey: "settings.playerLayout.apple" },
];

const { t } = useI18n();
const settings = useSettingsStore();
const { immersive, onBarEnter, onBarLeave } = useFullPlayer();
const { isFullscreen, toggleFullscreen } = useWindowControls();

withDefaults(
  defineProps<{
    /** 手机布局：隐藏桌面全屏与窗口按钮，布局切换入口与桌面保持一致 */
    mobile?: boolean;
  }>(),
  { mobile: false },
);

/** 布局弹层是否打开；打开期间顶栏保持可见 */
const layoutPopoverOpen = ref(false);

/**
 * 切换播放器布局，先收起弹层避免其被布局过渡的快照分组盖住
 * @param layout - 目标布局
 */
const selectLayout = (layout: PlayerLayout): void => {
  layoutPopoverOpen.value = false;
  settings.player.layout = layout;
};
</script>

<template>
  <div
    data-player-layout="top-bar"
    class="absolute top-0 inset-x-0 h-14 z-10 app-drag-region transition-opacity duration-400 flex items-center justify-between px-3"
    :class="immersive && !layoutPopoverOpen ? 'opacity-0 pointer-events-none' : 'opacity-100'"
    @mouseenter="onBarEnter"
    @mouseleave="onBarLeave"
  >
    <div class="app-no-drag flex items-center gap-2">
      <!-- 左侧内容 -->
      <slot name="left" />
    </div>
    <div class="app-no-drag flex items-center gap-2 sm:gap-3">
      <SPopover
        v-model:open="layoutPopoverOpen"
        trigger="click"
        side="bottom"
        align="end"
        :side-offset="8"
        cover
        :content-class="mobile ? 'layout-switcher' : ''"
      >
        <template #trigger>
          <SButton
            data-ui="layout-switcher-trigger"
            type="cover"
            variant="ghost"
            circle
            :size="mobile ? 44 : 40"
            :aria-label="t('settings.playerLayout.label')"
            :aria-expanded="layoutPopoverOpen"
            :title="t('settings.playerLayout.label')"
          >
            <template #icon><IconLucideLayoutTemplate /></template>
          </SButton>
        </template>
        <div class="flex flex-col gap-2.5" data-ui="layout-switcher">
          <div class="flex items-center justify-between gap-3">
            <h4 class="m-0 text-sm font-semibold leading-tight text-cover">
              {{ t("settings.playerLayout.label") }}
            </h4>
            <span class="text-[11px] leading-none text-cover/45">选择播放页样式</span>
          </div>
          <div
            role="radiogroup"
            :aria-label="t('settings.playerLayout.label')"
            class="grid grid-cols-2 gap-2"
          >
            <div
              v-for="option in LAYOUT_OPTIONS"
              :key="option.value"
              role="radio"
              tabindex="0"
              :data-layout-option="option.value"
              :aria-checked="settings.player.layout === option.value"
              class="flex flex-col items-center gap-1.5 rounded-xl p-2 cursor-pointer transition-[background-color,transform] duration-150 outline-none focus-visible:bg-cover/12 active:scale-[0.98]"
              :class="
                settings.player.layout === option.value
                  ? 'bg-cover/14 text-cover ring-1 ring-cover/25'
                  : 'text-cover/65 hover:bg-cover/8 active:bg-cover/12'
              "
              @click="selectLayout(option.value)"
              @keydown.enter.prevent="selectLayout(option.value)"
              @keydown.space.prevent="selectLayout(option.value)"
            >
              <!-- 布局示意 -->
              <div
                class="relative w-28 aspect-[16/10] rounded-lg overflow-hidden bg-cover/8 border border-solid transition-colors"
                :class="
                  settings.player.layout === option.value ? 'border-cover/70' : 'border-cover/15'
                "
              >
                <span
                  v-if="option.value === 'classic'"
                  class="absolute left-[12%] top-1/2 -translate-y-1/2 w-[30%] aspect-square rounded-md bg-cover/45"
                />
                <span
                  v-else-if="option.value === 'fullCover'"
                  class="layout-preview-cover absolute inset-y-0 left-0 w-[60%] bg-cover/45"
                />
                <span
                  v-else-if="option.value === 'apple'"
                  class="absolute left-[14%] top-1/2 -translate-y-1/2 w-[24%] flex flex-col gap-1"
                >
                  <span class="w-full aspect-square rounded-sm bg-cover/45" />
                  <span class="h-0.5 w-full rounded-full bg-cover/30" />
                  <span class="h-0.5 w-[60%] self-center rounded-full bg-cover/30" />
                </span>
                <span
                  class="absolute right-[10%] top-1/2 -translate-y-1/2 flex flex-col gap-1"
                  :class="option.value === 'fullLyric' ? 'left-[10%]' : 'w-[36%]'"
                >
                  <span class="h-1 w-[70%] rounded-full bg-cover/30" />
                  <span class="h-1 w-full rounded-full bg-cover/70" />
                  <span class="h-1 w-[85%] rounded-full bg-cover/30" />
                </span>
                <span
                  v-if="settings.player.layout === option.value"
                  class="absolute right-1 top-1 grid size-4 place-items-center rounded-full bg-cover text-cover-base shadow-sm"
                  aria-hidden="true"
                >
                  <IconLucideCheck class="size-3" />
                </span>
              </div>
              <span
                class="text-[11px] leading-none"
                :class="settings.player.layout === option.value ? 'font-semibold' : ''"
              >
                {{ t(option.labelKey) }}
              </span>
            </div>
          </div>
        </div>
      </SPopover>
      <slot name="right" />
      <SButton v-if="!mobile" type="cover" variant="ghost" circle :size="40" @click="toggleFullscreen">
        <template #icon>
          <IconLucideMinimize v-if="isFullscreen" />
          <IconLucideMaximize v-else />
        </template>
      </SButton>
      <WindowControls v-if="!mobile" cover />
    </div>
  </div>
</template>

<style scoped>
.layout-preview-cover {
  mask-image: linear-gradient(to right, #000 40%, transparent);
}
</style>

<style>
/* 手机端布局选择弹层：不超出视口，矮屏（横屏）可滚动 */
.layout-switcher {
  box-sizing: border-box;
  width: min(296px, calc(100vw - 24px)) !important;
  max-width: calc(100vw - 24px);
  max-height: calc(100dvh - var(--sai-top, 0px) - var(--sai-bottom, 0px) - 24px);
  overflow-y: auto;
  overscroll-behavior: contain;
  -webkit-overflow-scrolling: touch;
}

.layout-switcher [data-layout-option] {
  min-height: 92px;
}
</style>