<script setup lang="ts">
import type { QualityLevel } from "@/utils/quality";
import { useStatusStore } from "@/stores/status";
import { useMediaStore } from "@/stores/media";
import { useSettingsStore } from "@/stores/settings";
import { useFavorite } from "@/composables/useFavorite";
import { useDownload, buildDownloadQualityItems } from "@/composables/useDownload";
import { usePlaylistPicker } from "@/composables/usePlaylistPicker";
import { useTimeFormat } from "@/composables/useTimeFormat";
import { useProgressLyric } from "@/composables/useProgressLyric";
import * as player from "@/core/player";
import { useFullPlayer } from "../context";

const status = useStatusStore();
const media = useMediaStore();
const settings = useSettingsStore();
const fav = useFavorite();
const { enqueue: enqueueDownload } = useDownload();
const { t } = useI18n();
const { isPlaying, isLoading, position, duration, repeatMode, shuffleMode, heartMode, fmMode } =
  storeToRefs(status);
const { immersive, onBarEnter, onBarLeave } = useFullPlayer();

const { timeDisplay, toggleTimeFormat } = useTimeFormat();
const { snapToNearestLyric } = useProgressLyric();

/** 加载中的歌曲使用队列当前项兜底 */
const displayTrack = computed(() => media.track ?? status.currentTrack);
const hasTrack = computed(() => !!displayTrack.value);

const canDownload = computed(
  () =>
    !!displayTrack.value &&
    displayTrack.value.source !== "local" &&
    displayTrack.value.source !== "plugin" &&
    settings.system.download.enabled,
);

const downloadQualityItems = computed(() =>
  buildDownloadQualityItems(t("download.qualityDefault")),
);

const onDownloadSelect = (key: string): void => {
  if (!displayTrack.value) return;
  void enqueueDownload(displayTrack.value, key ? { quality: key as QualityLevel } : {});
};

const onSeekDragEnd = (value: number): void => {
  player.seek(snapToNearestLyric(value));
};

const {
  open: pickerOpen,
  tracks: pickerTracks,
  mode: pickerMode,
  openPicker,
} = usePlaylistPicker();

const showComments = (): void => {
  if (displayTrack.value) status.showComments(displayTrack.value);
};
</script>

<template>
  <div
    data-player-layout="bottom-bar"
    class="mobile-bottom-bar absolute bottom-0 inset-x-0 z-10 px-4 pb-2 pt-1 transition-opacity duration-400"
    :class="immersive ? 'opacity-0 pointer-events-none' : 'opacity-100'"
    @mouseenter="onBarEnter"
    @mouseleave="onBarLeave"
  >
    <!-- 次要操作：收藏 / 评论 / 加歌单 / 下载，右侧队列与更多 -->
    <div class="flex items-center justify-between gap-2">
      <div class="flex items-center gap-1 min-w-0">
        <SButton
          v-if="displayTrack?.source !== 'plugin'"
          type="cover"
          variant="ghost"
          circle
          :size="44"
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
          type="cover"
          variant="ghost"
          circle
          :size="44"
          :disabled="!hasTrack"
          @click="showComments"
        >
          <template #icon><IconLucideMessageCircle /></template>
        </SButton>
        <SButton
          v-if="displayTrack?.source === 'local' || displayTrack?.source === 'netease'"
          type="cover"
          variant="ghost"
          circle
          :size="44"
          @click="displayTrack && openPicker([displayTrack])"
        >
          <template #icon><IconLucideListPlus /></template>
        </SButton>
        <SDropdownMenu
          v-if="canDownload"
          :items="downloadQualityItems"
          cover
          side="top"
          align="start"
          @select="onDownloadSelect"
        >
          <template #trigger>
            <SButton type="cover" variant="ghost" circle :size="44">
              <template #icon><IconLucideDownload /></template>
            </SButton>
          </template>
        </SDropdownMenu>
      </div>
      <Toolbar cover mobile />
    </div>

    <!-- 进度 -->
    <div class="flex items-center gap-2 mt-0.5">
      <span
        class="text-xs text-cover/50 tabular-nums min-w-9 text-center cursor-pointer px-1 py-0.5 rounded-md"
        @click="toggleTimeFormat"
      >
        {{ timeDisplay[0] }}
      </span>
      <SSlider
        :model-value="position"
        :glow="status.transitioning"
        :min="0"
        :max="duration"
        :step="100"
        :always-show-thumb="false"
        cover
        class="flex-1"
        @drag-end="onSeekDragEnd"
      />
      <span
        class="text-xs text-cover/50 tabular-nums min-w-9 text-center cursor-pointer px-1 py-0.5 rounded-md"
        @click="toggleTimeFormat"
      >
        {{ timeDisplay[1] }}
      </span>
    </div>

    <!-- 主控制 -->
    <div class="mobile-bottom-main flex items-center justify-center gap-4 mt-1">
      <SButton
        class="mobile-bottom-secondary"
        type="cover"
        variant="ghost"
        circle
        :size="44"
        @click="
          fmMode
            ? player.dislikeFmTrack()
            : heartMode
              ? player.exitHeartMode()
              : player.toggleShuffleMode()
        "
      >
        <template #icon>
          <IconLucideHeartOff v-if="fmMode" />
          <IconSpHeartMode v-else-if="heartMode" />
          <IconLucideShuffle v-else-if="shuffleMode === 'on'" />
          <IconSpPlayOrder v-else />
        </template>
      </SButton>
      <SButton
        class="mobile-bottom-secondary"
        type="cover"
        variant="ghost"
        circle
        :size="44"
        :disabled="!hasTrack || fmMode"
        @click="player.prevTrack()"
      >
        <template #icon><IconLucideSkipBack /></template>
      </SButton>
      <SButton
        class="mobile-bottom-play"
        type="cover"
        variant="secondary"
        :size="54"
        circle
        :loading="isLoading"
        :disabled="!hasTrack && !isLoading"
        @click="player.togglePlay()"
      >
        <template #icon>
          <SIconSwap :active="isPlaying">
            <template #on><IconLucidePause /></template>
            <template #off><IconLucidePlay /></template>
          </SIconSwap>
        </template>
      </SButton>
      <SButton
        class="mobile-bottom-secondary"
        type="cover"
        variant="ghost"
        circle
        :size="44"
        :disabled="!hasTrack"
        @click="player.nextTrack()"
      >
        <template #icon><IconLucideSkipForward /></template>
      </SButton>
      <SButton
        class="mobile-bottom-secondary"
        type="cover"
        variant="ghost"
        circle
        :size="44"
        :disabled="fmMode"
        :class="fmMode ? 'opacity-40' : 'opacity-100'"
        @click="player.cycleRepeatMode()"
      >
        <template #icon>
          <IconLucideInfinity v-if="fmMode" />
          <IconLucideRepeat1 v-else-if="repeatMode === 'one'" />
          <IconLucideRepeat v-else />
        </template>
      </SButton>
    </div>
  </div>
  <PlaylistPickerDialog v-model:open="pickerOpen" :mode="pickerMode" :tracks="pickerTracks" />
</template>

<style scoped>
.mobile-bottom-bar {
  background: linear-gradient(to top, rgb(0 0 0 / 0.38), transparent);
}

/* 矮屏横屏：减少底部操作区占用的高度，把空间留给歌词和封面 */
@media (orientation: landscape) and (max-height: 540px) {
  .mobile-bottom-bar {
    padding-top: 0;
  }

  .mobile-bottom-main {
    margin-top: 2px;
    gap: 10px;
  }

  .mobile-bottom-main .mobile-bottom-secondary {
    width: 40px !important;
    height: 40px !important;
  }

  .mobile-bottom-main .mobile-bottom-play {
    width: 46px !important;
    height: 46px !important;
  }
}
</style>

