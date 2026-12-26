<script setup lang="ts">
import { useStatusStore } from "@/stores/status";
import { useMediaStore } from "@/stores/media";
import { useFavorite } from "@/composables/useFavorite";
import { usePlaylistPicker } from "@/composables/usePlaylistPicker";
import { useDownload } from "@/composables/useDownload";
import { useTimeFormat } from "@/composables/useTimeFormat";
import { useProgressLyric } from "@/composables/useProgressLyric";
import { setPlayerExpanded } from "@/services/playerTransition";
import { formatTime } from "@/utils/time";
import { useFullPlayer } from "../context";
import * as player from "@/core/player";
import type { DropdownMenuItem } from "@/components/ui/SDropdownMenu.vue";
import IconLucideMessageCircle from "~icons/lucide/message-circle";
import IconLucideDownload from "~icons/lucide/download";
import IconLucideListMusic from "~icons/lucide/list-music";
import IconLucideAudioWaveform from "~icons/lucide/audio-waveform";
import PlayerCover from "../shared/PlayerCover.vue";
import PlayerData from "./standard/PlayerData.vue";
import PlayerLyric from "../shared/PlayerLyric.vue";
import PlayerTopBar from "../shared/PlayerTopBar.vue";
import PlayerControls from "../../PlayerControls.vue";
import QueuePanel from "../shared/QueuePanel.vue";

const status = useStatusStore();
const media = useMediaStore();
const { t } = useI18n();
const fav = useFavorite();
const { open: openPlaylistPicker } = usePlaylistPicker();
const { enqueue: enqueueDownload } = useDownload();
const { onMainMove } = useFullPlayer();
const { timeDisplay, toggleTimeFormat } = useTimeFormat();
const { snapToNearestLyric } = useProgressLyric();
const { position, duration } = storeToRefs(status);

const displayTrack = computed(() => media.track ?? status.currentTrack);
const hasTrack = computed(() => !!displayTrack.value);
/** 播放器尚未拿到音频时长时，用歌曲元信息兜底，避免右侧显示 0:00 */
const displayDuration = computed(() => duration.value || displayTrack.value?.duration || 0);
const durationText = computed(() => formatTime(displayDuration.value));

const moreOpen = ref(false);

const onSeekDragEnd = (value: number): void => {
  player.seek(snapToNearestLyric(value));
};

const addToPlaylist = (): void => {
  if (displayTrack.value) openPlaylistPicker([displayTrack.value]);
};

const canDownload = computed(
  () =>
    !!displayTrack.value &&
    displayTrack.value.source !== "local" &&
    displayTrack.value.source !== "plugin",
);

const moreMenuItems = computed<DropdownMenuItem[]>(() => [
  {
    key: "comments",
    label: t("player.comments"),
    icon: IconLucideMessageCircle,
    disabled: !hasTrack.value,
  },
  {
    key: "download",
    label: t("player.download"),
    icon: IconLucideDownload,
    disabled: !canDownload.value,
  },
  {
    key: "queue",
    label: t("player.queue"),
    icon: IconLucideListMusic,
  },
  {
    key: "audioInfo",
    label: t("quality.outputInfo"),
    icon: IconLucideAudioWaveform,
    separator: true,
  },
]);

const onMoreSelect = (key: string): void => {
  moreOpen.value = false;
  const track = displayTrack.value;
  if (key === "comments" && track) status.showComments(track);
  else if (key === "download" && track) void enqueueDownload(track, {});
  else if (key === "queue") status.fullQueueOpen = true;
  else if (key === "audioInfo") status.audioInfoOpen = true;
};

const closePlayer = (): void => {
  moreOpen.value = false;
  setPlayerExpanded(false);
};
</script>

<template>
  <div
    class="mobile-legacy-player"
    @pointerdown="onMainMove"
    @touchstart.passive="onMainMove"
  >
    <!-- 模糊封面背景，模拟旧版从主界面模糊层展开的观感 -->
    <div class="mobile-legacy-bg">
      <PlayerCover class="size-full" />
    </div>
    <div class="mobile-legacy-scrim" />

    <PlayerTopBar mobile>
      <template #left>
        <SButton
          type="cover"
          variant="ghost"
          circle
          :size="44"
          :aria-label="t('player.collapse')"
          @click="closePlayer"
        >
          <template #icon><IconLucideChevronDown /></template>
        </SButton>
      </template>
    </PlayerTopBar>

    <div class="mobile-legacy-body">
      <div v-if="status.fullQueueOpen" class="mobile-legacy-queue">
        <QueuePanel @close="status.fullQueueOpen = false" />
      </div>

      <!-- 播放页：封面 → 信息 → AMLL 歌词（无框）→ 进度 → 控制按钮 -->
      <section v-else class="mobile-legacy-main">
        <div class="mobile-legacy-cover">
          <PlayerCover class="size-full" />
          <div class="mobile-legacy-cover-shade" aria-hidden="true" />
        </div>

        <div class="mobile-legacy-data">
          <PlayerData align="center">
            <template #actions>
              <SButton
                v-if="displayTrack?.source !== 'plugin'"
                type="cover"
                variant="ghost"
                circle
                :size="32"
                :disabled="!hasTrack || !fav.isSupported(displayTrack)"
                @click="fav.toggle(displayTrack)"
              >
                <template #icon>
                  <SIconSwap :active="fav.isLiked(displayTrack)">
                    <template #on><IconMaterialSymbolsFavoriteRounded /></template>
                    <template #off><IconMaterialSymbolsFavoriteOutlineRounded /></template>
                  </SIconSwap>
                </template>
              </SButton>
              <SButton
                v-if="displayTrack?.source === 'local' || displayTrack?.source === 'netease'"
                type="cover"
                variant="ghost"
                circle
                :size="32"
                @click="addToPlaylist"
              >
                <template #icon><IconLucideListPlus /></template>
              </SButton>
              <SDropdownMenu
                v-model:open="moreOpen"
                :items="moreMenuItems"
                cover
                side="bottom"
                align="end"
                @select="onMoreSelect"
              >
                <template #trigger>
                  <SButton type="cover" variant="ghost" circle :size="32">
                    <template #icon><IconLucideMoreHorizontal /></template>
                  </SButton>
                </template>
              </SDropdownMenu>
            </template>
          </PlayerData>
        </div>

        <!-- 歌词：直接复用项目 AMLL 样式，不加任何卡片框 -->
        <div class="mobile-legacy-lyric">
          <PlayerLyric :visible="true" :align-position="0.42" engine="amll" />
        </div>

        <!-- 进度 -->
        <div class="mobile-legacy-progress">
          <span class="mobile-legacy-time" @click="toggleTimeFormat">{{ timeDisplay[0] }}</span>
          <SSlider
            :model-value="position"
            :glow="status.transitioning"
            :min="0"
            :max="displayDuration"
            :step="100"
            :always-show-thumb="false"
            cover
            class="flex-1"
            @drag-end="onSeekDragEnd"
          />
          <span class="mobile-legacy-time" @click="toggleTimeFormat">{{ durationText }}</span>
        </div>

        <!-- 控制区：随机 / 上一首 / 播放 / 下一首 / 循环 -->
        <div class="mobile-legacy-controls">
          <PlayerControls />
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.mobile-legacy-player {
  position: absolute;
  /* 上探整个顶栏 + 状态栏/刘海安全区，避免顶部露出后面播放器背景形成色带 */
  inset: calc(-56px - var(--sai-top, env(safe-area-inset-top, 0px))) 0 0;
  overflow: hidden;
  color: rgb(var(--s-cover));
}

.mobile-legacy-bg {
  position: absolute;
  inset: -10%;
  z-index: 0;
  filter: blur(46px) brightness(0.68) saturate(1.3);
  transform: scale(1.16);
  pointer-events: none;
}

.mobile-legacy-scrim {
  position: absolute;
  inset: 0;
  z-index: 1;
  background:
    linear-gradient(
      to bottom,
      rgb(0 0 0 / 0.32),
      transparent 11%,
      rgb(0 0 0 / 0.02) 26%,
      rgb(0 0 0 / 0.15) 34%,
      rgb(0 0 0 / 0.44) 40%,
      rgb(0 0 0 / 0.56) 46%,
      rgb(0 0 0 / 0.58) 54%,
      rgb(0 0 0 / 0.52) 72%,
      rgb(0 0 0 / 0.54) 100%
    ),
    radial-gradient(circle at 50% 30%, rgb(0 0 0 / 0), rgb(0 0 0 / 0.22));
  pointer-events: none;
}

.mobile-legacy-body {
  position: absolute;
  /* 顶栏高度 + 状态栏安全区（沉浸式下状态栏隐藏时安全区只剩刘海高度） */
  inset: calc(56px + var(--sai-top, env(safe-area-inset-top, 0px))) 0 0;
  z-index: 2;
  touch-action: pan-y;
}

.mobile-legacy-queue {
  height: 100%;
  padding: 0 12px 12px;
}

.mobile-legacy-main {
  display: flex;
  height: 100%;
  flex-direction: column;
  align-items: center;
  gap: clamp(8px, 1.4vh, 14px);
  padding: 0 0 calc(14px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
}

/* 经典默认：封面从屏幕最顶端铺满，高度约半屏，底部淡出到同图模糊层 */
.mobile-legacy-cover {
  position: relative;
  z-index: 1;
  width: 100%;
  height: clamp(260px, 50dvh, 600px);
  aspect-ratio: auto;
  flex: none;
  margin-top: calc(-56px - var(--sai-top, env(safe-area-inset-top, 0px)));
  overflow: hidden;
  border-radius: 0;
  box-shadow: none;
  -webkit-mask-image: linear-gradient(
    to bottom,
    #000 0%,
    #000 50%,
    rgb(0 0 0 / 0.82) 64%,
    rgb(0 0 0 / 0.42) 78%,
    rgb(0 0 0 / 0.08) 90%,
    transparent 100%
  );
  mask-image: linear-gradient(
    to bottom,
    #000 0%,
    #000 50%,
    rgb(0 0 0 / 0.82) 64%,
    rgb(0 0 0 / 0.42) 78%,
    rgb(0 0 0 / 0.08) 90%,
    transparent 100%
  );
}

/* 封面自身下缘压暗，避免封面底部的原图文字透到歌名/歌手下方形成重影 */
.mobile-legacy-cover-shade {
  position: absolute;
  inset: 0;
  z-index: 2;
  pointer-events: none;
  background: linear-gradient(
    180deg,
    transparent 0%,
    transparent 58%,
    rgb(7 8 12 / 12%) 66%,
    rgb(7 8 12 / 72%) 73%,
    rgb(7 8 12 / 94%) 80%,
    rgb(7 8 12 / 97%) 88%,
    rgb(7 8 12 / 98%) 100%
  );
}

.mobile-legacy-data {
  position: relative;
  z-index: 2;
  flex: none;
  width: 100%;
  margin-top: clamp(-132px, -12dvh, -96px);
  padding: 0 18px;
}

.mobile-legacy-data :deep(.player-data) {
  gap: 2px;
  font-size: 14px;
  align-items: stretch;
  text-align: left;
  text-shadow: 0 1px 14px rgb(0 0 0 / 0.65);
}

.mobile-legacy-data :deep(.player-data > .flex:first-child) {
  justify-content: flex-start;
}

.mobile-legacy-data :deep(.player-data > .flex:first-child > .min-w-0) {
  flex: 1 1 auto;
  max-width: calc(100% - 144px);
}

/* 歌曲行内操作（收藏 / 加歌单 / 更多）保证 44px 触控面积 */
.mobile-legacy-data :deep(.player-data > .flex:first-child > div:last-child) {
  gap: 0;
}

.mobile-legacy-data :deep(.player-data .s-button) {
  width: var(--ds-touch, 44px) !important;
  height: var(--ds-touch, 44px) !important;
}

.mobile-legacy-data :deep(.player-data .text-\[2em\]) {
  font-size: 1.3em;
  letter-spacing: -0.01em;
}

.mobile-legacy-data :deep(.player-data > .flex.items-center.gap-1\.5) {
  margin-top: 0;
  margin-bottom: 0;
}

/* 歌词区：无卡片框，直接铺在背景上 */
.mobile-legacy-lyric {
  display: flex;
  flex: 1 1 auto;
  flex-direction: column;
  width: 100%;
  min-height: 0;
  padding: 0 18px;
  overflow: hidden;
}

.mobile-legacy-lyric :deep(.mobile-lyric),
.mobile-legacy-lyric :deep(.player-lyric) {
  height: 100%;
}

/* 中段歌词字号收一档，避免挤压上下控制区 */
.mobile-legacy-lyric :deep(.lyric-area) {
  font-size: clamp(16px, 3.9vw, 24px) !important;
}

.mobile-legacy-progress {
  display: flex;
  flex: none;
  align-items: center;
  gap: 8px;
  width: 100%;
  max-width: 440px;
  padding: 0 18px;
  box-sizing: border-box;
}

.mobile-legacy-time {
  min-width: 38px;
  text-align: center;
  font-size: 11px;
  color: rgb(var(--s-cover) / 0.6);
  font-variant-numeric: tabular-nums;
  cursor: pointer;
}

.mobile-legacy-controls {
  flex: none;
  width: 100%;
  max-width: 440px;
  padding: 0 18px;
  box-sizing: border-box;
}

.mobile-legacy-controls :deep(.player-controls) {
  justify-content: space-between;
  gap: 0;
}

.mobile-legacy-controls :deep(.player-controls > button:nth-child(3)) {
  background: rgb(var(--s-primary));
  color: rgb(var(--s-on-primary));
  box-shadow: 0 8px 22px rgb(var(--s-primary) / 0.3);
  width: 56px !important;
  height: 56px !important;
}

.mobile-legacy-controls :deep(.player-controls > button) {
  width: 46px !important;
  height: 46px !important;
}

.mobile-legacy-controls :deep(.player-controls > button:not(:nth-child(3))) {
  color: rgb(var(--s-cover) / 0.76);
}


/* 手机横屏：左侧封面 / 信息 / 进度 / 控制，右侧整列无框歌词 */
@media (orientation: landscape) and (max-height: 540px) {
  .mobile-legacy-main {
    display: grid;
    grid-template-columns: minmax(0, 44%) minmax(0, 1fr);
    grid-template-rows: minmax(0, 1fr) auto auto auto auto minmax(0, 1fr);
    align-items: center;
    column-gap: clamp(16px, 3.2vw, 40px);
    row-gap: clamp(4px, 1.1vh, 8px);
    padding: clamp(4px, 1.2vh, 10px) clamp(18px, 3vw, 40px)
      calc(clamp(6px, 1.4vh, 12px) + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
  }

  .mobile-legacy-cover {
    grid-column: 1;
    grid-row: 2;
    justify-self: center;
    width: min(44vh, 28vw);
    height: auto;
    aspect-ratio: 1;
    margin-top: 0;
    border-radius: 18px;
    -webkit-mask-image: none;
    mask-image: none;
    box-shadow:
      0 2px 4px rgb(0 0 0 / 0.18),
      0 12px 30px rgb(0 0 0 / 0.4);
  }

  .mobile-legacy-cover-shade {
    display: none;
  }

  .mobile-legacy-data {
    grid-column: 1;
    grid-row: 3;
    justify-self: center;
    width: 100%;
    max-width: min(100%, 420px);
    margin-top: 0;
    padding: 0;
  }

  .mobile-legacy-data :deep(.player-data) {
    gap: 2px;
    font-size: 12px;
  }

  .mobile-legacy-data :deep(.player-data .text-\[2em\]) {
    font-size: 1.5em;
  }

  .mobile-legacy-lyric {
    grid-column: 2;
    grid-row: 1 / -1;
    align-self: stretch;
    width: 100%;
    height: 100%;
    min-height: 0;
    padding: 0;
  }

  .mobile-legacy-lyric :deep(.lyric-area) {
    font-size: clamp(15px, 4.2vh, 22px) !important;
  }

  .mobile-legacy-progress {
    grid-column: 1;
    grid-row: 4;
    justify-self: center;
    width: min(100%, 400px);
    padding: 0;
  }

  .mobile-legacy-controls {
    grid-column: 1;
    grid-row: 5;
    justify-self: center;
    width: min(100%, 400px);
    padding: 0;
  }

  .mobile-legacy-controls :deep(.player-controls > button) {
    width: 42px !important;
    height: 42px !important;
  }

  .mobile-legacy-controls :deep(.player-controls > button:nth-child(3)) {
    width: 50px !important;
    height: 50px !important;
  }
}

@media (orientation: landscape) and (max-height: 400px) {
  .mobile-legacy-cover {
    width: min(36vh, 22vw);
    border-radius: 14px;
  }

  .mobile-legacy-main {
    row-gap: 3px;
    padding-top: 2px;
    padding-bottom: 4px;
  }

  .mobile-legacy-lyric :deep(.lyric-area) {
    font-size: clamp(14px, 4vh, 18px) !important;
  }
}
@media (orientation: portrait) and (max-height: 720px) {
  .mobile-legacy-main {
    gap: 8px;
    padding: 0 0 calc(12px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
  }

  .mobile-legacy-cover {
    height: clamp(240px, 48dvh, 420px);
    border-radius: 0;
  }

  .mobile-legacy-data {
    margin-top: clamp(-116px, -11dvh, -88px);
  }

  .mobile-legacy-lyric :deep(.lyric-area) {
    font-size: clamp(14px, 3.4vw, 20px) !important;
  }
}
</style>
