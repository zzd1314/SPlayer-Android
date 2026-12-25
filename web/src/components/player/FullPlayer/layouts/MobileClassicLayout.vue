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
import { getQualityLabel } from "@/utils/quality";
import { useFullPlayer } from "../context";
import * as player from "@/core/player";
import { useSwipe } from "@vueuse/core";
import { findLyricIndex } from "lyric-kit";
import type { DropdownMenuItem } from "@/components/ui/SDropdownMenu.vue";
import IconLucideMessageCircle from "~icons/lucide/message-circle";
import IconLucideDownload from "~icons/lucide/download";
import IconLucideListMusic from "~icons/lucide/list-music";
import IconLucideAudioWaveform from "~icons/lucide/audio-waveform";
import IconLucideChevronsLeft from "~icons/lucide/chevrons-left";
import IconLucideMusic2 from "~icons/lucide/music-2";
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
const hasLyric = computed(() => media.parsedLyric.length > 0);
/** 播放器尚未拿到音频时长时，用歌曲元信息兜底，避免右侧显示 0:00 */
const displayDuration = computed(() => duration.value || displayTrack.value?.duration || 0);
const durationText = computed(() => formatTime(displayDuration.value));
const albumName = computed(() => displayTrack.value?.album?.name ?? "");
const qualityLabel = computed(() => {
  const quality = media.detail?.quality ?? displayTrack.value?.quality;
  return quality ? getQualityLabel(quality) : "";
});

/** 封面底部叠加的当前歌词，和旧版播放页保持一致 */
const currentLyric = computed(() => {
  const lyrics = media.parsedLyric;
  if (!lyrics.length) return "";
  const index = findLyricIndex(lyrics, position.value);
  const line =
    index === -1 ? (position.value <= 0 ? lyrics[0] : undefined) : lyrics[index];
  if (!line) return "";
  return line.words?.map((word) => word.word).join("") || line.translatedLyric || "";
});

/** 信息页下方的后续歌词预览，填补封面与控制区之间的留白 */
const upcomingLyrics = computed(() => {
  const lyrics = media.parsedLyric;
  if (lyrics.length === 0) return [];
  const index = findLyricIndex(lyrics, position.value);
  if (index === -1) return [];
  return lyrics
    .slice(index + 1, index + 4)
    .map((line) => line.words?.map((word) => word.word).join("") || line.translatedLyric || "")
    .filter((text) => text.trim().length > 0);
});

/** 0 = 封面信息页，1 = 歌词页；无歌词时只有一页 */
const page = ref(0);
const moreOpen = ref(false);

const pageCount = computed(() => (hasLyric.value ? 2 : 1));

/** 歌词加载后自动停在信息页，避免从无歌词歌曲切到有歌词歌曲时跳到空白页 */
watch(hasLyric, (value) => {
  if (!value) page.value = 0;
});

const pageRef = shallowRef<HTMLElement | null>(null);

useSwipe(pageRef, {
  threshold: 60,
  onSwipeEnd(_event, direction) {
    if (direction === "left" && page.value < pageCount.value - 1) page.value += 1;
    else if (direction === "right" && page.value > 0) page.value -= 1;
  },
});

const togglePage = (target: number): void => {
  page.value = Math.min(Math.max(target, 0), pageCount.value - 1);
};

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

watch(page, () => {
  moreOpen.value = false;
});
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
      <template #right>
        <SButton
          type="cover"
          variant="ghost"
          circle
          :size="40"
          :aria-label="t('player.collapse')"
          @click="closePlayer"
        >
          <template #icon><IconLucideChevronDown /></template>
        </SButton>
      </template>
    </PlayerTopBar>

    <div ref="pageRef" class="mobile-legacy-body">
      <div v-if="status.fullQueueOpen" class="mobile-legacy-queue">
        <QueuePanel @close="status.fullQueueOpen = false" />
      </div>

      <template v-else>
        <!-- 信息页 -->
        <section v-show="page === 0" class="mobile-legacy-info">
          <div class="mobile-legacy-cover">
            <PlayerCover class="size-full" />
            <div v-if="currentLyric" class="mobile-legacy-cover-lyric">{{ currentLyric }}</div>
          </div>

          <div class="mobile-legacy-glass">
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
          </div>

          <!-- 后续歌词预览；没有歌词时用歌曲信息与波形填满剩余空间 -->
          <div v-if="upcomingLyrics.length > 0" class="mobile-legacy-upcoming">
            <p v-for="(line, index) in upcomingLyrics" :key="`${index}-${line}`">
              {{ line }}
            </p>
          </div>
          <div v-else class="mobile-legacy-fill">
            <div class="mobile-legacy-fill-card">
              <div class="mobile-legacy-fill-title">
                <IconLucideMusic2 v-if="!hasLyric" class="size-4 shrink-0 opacity-55" />
                <IconLucideChevronsLeft v-else class="size-4 shrink-0 opacity-55" />
                <span>{{ hasLyric ? "左滑查看歌词" : t("player.lyricMatch.noLyric") }}</span>
              </div>
              <p class="mobile-legacy-fill-meta">
                <span v-if="albumName">{{ albumName }}</span>
                <span>{{ durationText }}</span>
                <span v-if="qualityLabel">{{ qualityLabel }}</span>
              </p>
              <div class="mobile-legacy-wave" aria-hidden="true">
                <i v-for="index in 16" :key="index" />
              </div>
            </div>
          </div>
        </section>

        <!-- 歌词页 -->
        <section v-show="page === 1" class="mobile-legacy-lyrics">
          <div class="mobile-legacy-lyric-head">
            <div class="mobile-legacy-mini-cover">
              <PlayerCover class="size-full" />
            </div>
            <div class="min-w-0 flex-1">
              <div class="mobile-legacy-mini-title truncate">{{ displayTrack?.title }}</div>
              <div class="mobile-legacy-mini-artist truncate">
                {{ displayTrack?.artists?.map((artist) => artist.name).join(" / ") || t("playlist.unknownArtist") }}
              </div>
            </div>
            <SButton
              v-if="displayTrack?.source !== 'plugin'"
              type="cover"
              variant="ghost"
              circle
              :size="36"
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
          </div>
          <div class="mobile-legacy-lyric-body">
            <PlayerLyric
              v-if="page === 1 && hasLyric"
              :visible="true"
              :align-position="0.35"
            />
          </div>
        </section>

        <!-- 分页点：封面信息 / 歌词 -->
        <div v-if="hasLyric && pageCount > 1" class="mobile-legacy-dots">
          <button
            type="button"
            class="mobile-legacy-dot"
            :class="{ active: page === 0 }"
            aria-label="封面"
            @click="togglePage(0)"
          />
          <button
            type="button"
            class="mobile-legacy-dot"
            :class="{ active: page === 1 }"
            aria-label="歌词"
            @click="togglePage(1)"
          />
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.mobile-legacy-player {
  position: absolute;
  inset: -56px 0 0;
  overflow: hidden;
  color: rgb(var(--s-cover));
}

.mobile-legacy-bg {
  position: absolute;
  inset: -10%;
  z-index: 0;
  filter: blur(58px) brightness(0.46) saturate(1.35);
  transform: scale(1.16);
  pointer-events: none;
}

.mobile-legacy-scrim {
  position: absolute;
  inset: 0;
  z-index: 1;
  background:
    linear-gradient(to bottom, rgb(0 0 0 / 0.02), rgb(0 0 0 / 0.16) 46%, rgb(0 0 0 / 0.5)),
    radial-gradient(circle at 50% 30%, rgb(0 0 0 / 0), rgb(0 0 0 / 0.34));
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

.mobile-legacy-info {
  height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: flex-start;
  gap: clamp(14px, 2.4vh, 24px);
  padding: clamp(12px, 2.6vh, 26px) 16px calc(18px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
}

.mobile-legacy-cover {
  position: relative;
  width: min(64vw, 33vh);
  aspect-ratio: 1;
  border-radius: 26px;
  overflow: hidden;
  box-shadow:
    0 2px 4px rgb(0 0 0 / 0.18),
    0 26px 64px rgb(0 0 0 / 0.46);
  flex: none;
}

.mobile-legacy-cover::after {
  content: "";
  position: absolute;
  inset: 0;
  z-index: 1;
  pointer-events: none;
  background: linear-gradient(180deg, rgb(0 0 0 / 0.06) 62%, rgb(0 0 0 / 0.48) 100%);
}

.mobile-legacy-cover-lyric {
  position: absolute;
  left: 14px;
  right: 14px;
  bottom: 12px;
  z-index: 2;
  overflow: hidden;
  padding: 5px 10px;
  border-radius: 999px;
  background: rgb(0 0 0 / 0.3);
  border: 1px solid rgb(255 255 255 / 0.12);
  backdrop-filter: blur(10px);
  color: rgb(255 255 255 / 0.92);
  text-align: center;
  text-overflow: ellipsis;
  text-shadow: 0 1px 4px rgb(0 0 0 / 0.45);
  white-space: nowrap;
  pointer-events: none;
  font-size: 11px;
  line-height: 1.35;
}

.mobile-legacy-glass {
  position: relative;
  width: 100%;
  padding: 15px 16px 14px;
  border-radius: 26px;
  background: rgb(17 18 22 / 0.42);
  border: 1px solid rgb(255 255 255 / 0.1);
  box-shadow:
    0 18px 48px rgb(0 0 0 / 0.26),
    inset 0 1px 0 rgb(255 255 255 / 0.06);
  backdrop-filter: blur(28px) saturate(1.35);
  -webkit-backdrop-filter: blur(28px) saturate(1.35);
}

.mobile-legacy-data {
  width: 100%;
}

.mobile-legacy-data :deep(.player-data) {
  gap: 4px;
  font-size: 15px;
  align-items: stretch;
  text-align: left;
}

/* 信息区旧版是左对齐，标题右侧紧跟收藏/歌单/更多 */
.mobile-legacy-data :deep(.player-data > .flex:first-child) {
  justify-content: flex-start;
}

.mobile-legacy-data :deep(.player-data > .flex:first-child > .min-w-0) {
  flex: 1 1 auto;
  max-width: calc(100% - 104px);
}

.mobile-legacy-data :deep(.player-data .text-\[2em\]) {
  font-size: 1.35em;
  letter-spacing: -0.01em;
}

.mobile-legacy-data :deep(.player-data > .flex.items-center.gap-1\.5) {
  margin-top: 0;
  margin-bottom: 0;
}

.mobile-legacy-progress {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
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
  margin-top: 13px;
}

.mobile-legacy-controls :deep(.player-controls) {
  justify-content: space-between;
  gap: 0;
}

.mobile-legacy-controls :deep(.player-controls > button:nth-child(3)) {
  background: rgb(var(--s-primary));
  color: rgb(var(--s-on-primary));
  box-shadow: 0 8px 22px rgb(var(--s-primary) / 0.3);
}

.mobile-legacy-controls :deep(.player-controls > button:not(:nth-child(3))) {
  color: rgb(var(--s-cover) / 0.72);
}

.mobile-legacy-upcoming {
  display: flex;
  flex: 1 1 auto;
  min-height: 0;
  flex-direction: column;
  justify-content: center;
  gap: 2px;
  width: 100%;
  padding: 0 16px;
  text-align: center;
  mask-image: linear-gradient(to bottom, #000 62%, transparent 100%);
  -webkit-mask-image: linear-gradient(to bottom, #000 62%, transparent 100%);
  pointer-events: none;
}

.mobile-legacy-upcoming p {
  overflow: hidden;
  font-size: clamp(14px, 3.8vw, 16px);
  font-weight: 500;
  line-height: 1.7;
  color: rgb(var(--s-cover) / 0.56);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mobile-legacy-upcoming p:first-child {
  color: rgb(var(--s-cover) / 0.78);
}

/* 无歌词 / 尚未到第一句歌词时的占位信息，填满控制卡以下的空间 */
.mobile-legacy-fill {
  display: flex;
  flex: 1 1 auto;
  flex-direction: column;
  justify-content: center;
  width: 100%;
  min-height: 0;
  padding: 0 16px 8px;
}

.mobile-legacy-fill-card {
  display: flex;
  flex: 1 1 auto;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 7px;
  min-height: 0;
  padding: 16px 18px 14px;
  border: 1px solid rgb(255 255 255 / 0.07);
  border-radius: 20px;
  background: rgb(255 255 255 / 0.035);
  text-align: center;
}

.mobile-legacy-fill-title {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  color: rgb(var(--s-cover) / 0.7);
  font-size: 13px;
  font-weight: 600;
  line-height: 1.3;
}

.mobile-legacy-fill-meta {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 4px 8px;
  margin: 0;
  color: rgb(var(--s-cover) / 0.38);
  font-size: 10.5px;
  line-height: 1.35;
}

.mobile-legacy-fill-meta > span + span::before {
  content: "·";
  margin-right: 8px;
  opacity: 0.5;
}

.mobile-legacy-wave {
  display: flex;
  align-items: flex-end;
  gap: 3px;
  height: 22px;
  margin-top: 3px;
  opacity: 0.3;
  pointer-events: none;
}

.mobile-legacy-wave > i {
  width: 3px;
  height: 30%;
  border-radius: 999px;
  background: rgb(var(--s-cover));
  animation: mobile-legacy-wave 1.25s ease-in-out infinite alternate;
}

.mobile-legacy-wave > i:nth-child(3n) {
  animation-delay: -0.3s;
}
.mobile-legacy-wave > i:nth-child(3n + 1) {
  animation-delay: -0.6s;
}
.mobile-legacy-wave > i:nth-child(4n) {
  height: 58%;
}
.mobile-legacy-wave > i:nth-child(5n) {
  height: 86%;
}
.mobile-legacy-wave > i:nth-child(2n) {
  height: 68%;
}

@keyframes mobile-legacy-wave {
  from {
    transform: scaleY(0.38);
  }
  to {
    transform: scaleY(1);
  }
}

@media (prefers-reduced-motion: reduce) {
  .mobile-legacy-wave > i {
    animation: none;
  }
}

.mobile-legacy-lyrics {
  height: 100%;
  display: flex;
  flex-direction: column;
  padding: 4px 18px 26px;
}

.mobile-legacy-lyric-head {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 8px 10px;
  flex: none;
  border-radius: 18px;
  background: rgb(255 255 255 / 0.06);
  border: 1px solid rgb(255 255 255 / 0.08);
  backdrop-filter: blur(18px);
  -webkit-backdrop-filter: blur(18px);
}

.mobile-legacy-mini-cover {
  width: 48px;
  height: 48px;
  border-radius: 12px;
  overflow: hidden;
  box-shadow: 0 6px 18px rgb(0 0 0 / 0.25);
  flex: none;
}

.mobile-legacy-mini-title {
  font-size: 15px;
  font-weight: 600;
  line-height: 1.3;
}

.mobile-legacy-mini-artist {
  font-size: 12px;
  color: rgb(var(--s-cover) / 0.55);
  line-height: 1.4;
}

.mobile-legacy-lyric-body {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  margin-top: 8px;
}

.mobile-legacy-lyric-body :deep(.mobile-lyric),
.mobile-legacy-lyric-body :deep(.player-lyric) {
  height: 100%;
}

.mobile-legacy-lyric-body :deep(.lyric-area) {
  font-size: clamp(20px, 5.2vw, 27px) !important;
}

.mobile-legacy-dots {
  position: absolute;
  left: 50%;
  bottom: calc(8px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
  transform: translateX(-50%);
  display: flex;
  align-items: center;
  gap: 7px;
  z-index: 3;
}

.mobile-legacy-dot {
  width: 6px;
  height: 6px;
  padding: 0;
  border: 0;
  border-radius: 999px;
  background: rgb(var(--s-cover) / 0.28);
  transition:
    width 0.25s,
    background-color 0.25s;
}

.mobile-legacy-dot.active {
  width: 18px;
  background: rgb(var(--s-primary));
}

@media (max-height: 720px) {
  .mobile-legacy-info {
    gap: 12px;
    padding: 12px 16px calc(14px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
  }

  .mobile-legacy-cover {
    width: min(54vw, 30vh);
    border-radius: 22px;
  }

  .mobile-legacy-glass {
    padding: 12px 14px;
    border-radius: 22px;
  }

  .mobile-legacy-controls {
    margin-top: 8px;
  }
}
</style>
