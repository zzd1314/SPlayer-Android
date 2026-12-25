<script setup lang="ts">
import type { PlayerLayout } from "@/types/settings";
import { useStatusStore } from "@/stores/status";
import { useMediaStore } from "@/stores/media";
import { useFavorite } from "@/composables/useFavorite";
import { setPlayerExpanded } from "@/services/playerTransition";
import { formatTime } from "@/utils/time";
import { getQualityLabel } from "@/utils/quality";
import { findLyricIndex } from "lyric-kit";
import { useSwipe } from "@vueuse/core";
import { useFullPlayer } from "../context";
import MobileBottomBar from "./MobileBottomBar.vue";
import MobileClassicLayout from "./MobileClassicLayout.vue";
import IconLucideChevronsLeft from "~icons/lucide/chevrons-left";
import IconLucideMusic2 from "~icons/lucide/music-2";

const props = defineProps<{
  /** 当前选择的播放器布局，在手机上按对应风格重排 */
  variant: PlayerLayout;
}>();

const { t } = useI18n();
const status = useStatusStore();
const media = useMediaStore();
const fav = useFavorite();
const { showLyric } = storeToRefs(status);
const { onMainMove, onBarEnter, onBarLeave } = useFullPlayer();

const hasLyric = computed(() => media.parsedLyric.length > 0);
const isApple = computed(() => props.variant === "apple");

/** 苹果布局：0 = 封面控制，1 = 完整歌词页 */
const applePage = ref(0);
const applePageCount = computed(() => (hasLyric.value ? 2 : 1));

const displayTrack = computed(() => media.track ?? status.currentTrack);
const albumName = computed(() => displayTrack.value?.album?.name ?? "");
const trackDuration = computed(
  () => status.duration || displayTrack.value?.duration || 0,
);
const durationLabel = computed(() => formatTime(trackDuration.value));
const qualityLabel = computed(() => {
  const quality = media.detail?.quality ?? displayTrack.value?.quality;
  return quality ? getQualityLabel(quality) : "";
});
const sourceLabel = computed(() => {
  switch (displayTrack.value?.source) {
    case "netease":
      return "网易云";
    case "qq":
      return "QQ 音乐";
    case "kugou":
      return "酷狗";
    case "local":
      return "本地";
    case "streaming":
      return "流媒体";
    default:
      return "";
  }
});

/** 当前行歌词，只用于封面页的单行提示，不再堆叠多行预览 */
const currentLyric = computed(() => {
  const lyrics = media.parsedLyric;
  if (!lyrics.length) return "";
  const index = findLyricIndex(lyrics, status.position);
  if (index === -1 && status.position <= 0) {
    const first = lyrics[0];
    return (
      first.words?.map((word) => word.word).join("") ||
      first.translatedLyric ||
      ""
    );
  }
  if (index === -1) return "";
  const line = lyrics[index];
  return (
    line.words?.map((word) => word.word).join("") ||
    line.translatedLyric ||
    ""
  );
});

const applePageRef = shallowRef<HTMLElement | null>(null);
let appleSwipeBlocked = false;

useSwipe(applePageRef, {
  threshold: 60,
  onSwipeStart(event) {
    const target = event.target as HTMLElement | null;
    appleSwipeBlocked = !!target?.closest(
      "input, [role='slider'], .s-slider, button, a, .s-dropdown-menu",
    );
  },
  onSwipeEnd(_event, direction) {
    if (appleSwipeBlocked) {
      appleSwipeBlocked = false;
      return;
    }
    if (direction === "left" && applePage.value < applePageCount.value - 1) {
      applePage.value += 1;
    } else if (direction === "right" && applePage.value > 0) {
      applePage.value -= 1;
    }
  },
});

/** 苹果布局的歌词页 / 其他布局共享的歌词开关 */
const lyricActive = computed(() =>
  isApple.value ? applePage.value === 1 && hasLyric.value : showLyric.value,
);

const toggleLyric = (): void => {
  if (status.fullQueueOpen) {
    status.fullQueueOpen = false;
    if (isApple.value) applePage.value = 0;
    else showLyric.value = true;
    return;
  }
  if (isApple.value) {
    applePage.value = applePage.value === 1 ? 0 : 1;
  } else {
    showLyric.value = !showLyric.value;
  }
};

// 歌词加载完成后仍停在封面页；切歌或收起播放器时回到封面
watch(hasLyric, (value) => {
  if (!value) applePage.value = 0;
});
watch(
  () => media.track?.id,
  () => {
    applePage.value = 0;
  },
);
watch(
  () => status.isPlayerExpanded,
  (expanded) => {
    if (!expanded) applePage.value = 0;
  },
);
</script>

<template>
  <div
    class="mobile-player"
    data-ui="mobile-player"
    @pointerdown="onMainMove"
    @touchstart.passive="onMainMove"
  >
    <PlayerTopBar v-if="variant !== 'classic'" mobile>
      <template #left>
        <SButton
          type="cover"
          variant="ghost"
          circle
          :size="40"
          :aria-label="t('player.collapse')"
          @click="setPlayerExpanded(false)"
        >
          <template #icon><IconLucideChevronDown /></template>
        </SButton>
        <SButton
          v-if="variant === 'classic' || variant === 'apple'"
          type="cover"
          variant="ghost"
          circle
          :size="40"
          :disabled="!hasLyric"
          :class="lyricActive ? 'opacity-100' : 'opacity-40'"
          :aria-label="t('player.lyricToggle')"
          @click="toggleLyric"
        >
          <template #icon><IconLucideTextQuote /></template>
        </SButton>
      </template>
    </PlayerTopBar>

    <div class="mobile-player-body" :class="`mobile-body-${variant}`">
      <div v-if="status.fullQueueOpen" class="mobile-queue">
        <QueuePanel @close="status.fullQueueOpen = false" />
      </div>

      <!-- 全屏封面：封面铺满，信息与歌词压在下半屏 -->
      <div v-else-if="variant === 'fullCover'" class="mobile-fullcover">
        <div class="mobile-fullcover-bg">
          <PlayerCover class="size-full" />
        </div>
        <div class="mobile-fullcover-scrim" />
        <div class="mobile-fullcover-content">
          <PlayerData align="center" simple />
          <div class="mobile-lyric">
            <PlayerLyric :visible="!status.fullQueueOpen" />
          </div>
        </div>
      </div>

      <!-- 全屏歌词：信息收在顶部，歌词占满剩余空间 -->
      <div v-else-if="variant === 'fullLyric'" class="mobile-fullyric">
        <div class="mobile-fullyric-head">
          <PlayerData align="center" simple />
        </div>
        <div class="mobile-lyric">
          <PlayerLyric :visible="!status.fullQueueOpen" />
        </div>
      </div>

      <!-- AM 风格：封面控制页 + 左滑歌词页 -->
      <div v-else-if="variant === 'apple'" ref="applePageRef" class="mobile-apple">
        <section
          class="mobile-apple-page mobile-apple-info"
          :class="{ 'is-active': applePage === 0 }"
          :aria-hidden="applePage !== 0"
        >
          <div class="mobile-apple-cover">
            <PlayerCover class="size-full" />
          </div>
          <div class="mobile-apple-controls">
            <AppleControls />
          </div>

          <!-- 无歌词/单行歌词都填满控制区以下的剩余高度，避免下半屏空着 -->
          <div class="mobile-apple-fill">
            <div class="mobile-apple-now-card">
              <span class="mobile-apple-eyebrow">正在播放</span>
              <p v-if="currentLyric" class="mobile-apple-current-lyric">
                {{ currentLyric }}
              </p>
              <div v-else class="mobile-apple-no-lyric">
                <IconLucideMusic2 class="size-5 shrink-0 opacity-55" />
                <div class="min-w-0">
                  <div class="mobile-apple-no-lyric-title">
                    {{ t("player.lyricMatch.noLyric") }}
                  </div>
                  <div class="mobile-apple-no-lyric-sub">纯音乐，或歌词尚未收录</div>
                </div>
              </div>
              <div class="mobile-apple-wave" aria-hidden="true">
                <i v-for="index in 18" :key="index" />
              </div>
            </div>

            <div class="mobile-apple-meta-row">
              <span v-if="albumName" class="mobile-apple-chip">{{ albumName }}</span>
              <span class="mobile-apple-chip">{{ durationLabel }}</span>
              <span v-if="qualityLabel" class="mobile-apple-chip">{{ qualityLabel }}</span>
              <span v-if="sourceLabel" class="mobile-apple-chip">{{ sourceLabel }}</span>
            </div>

            <button
              v-if="hasLyric"
              type="button"
              class="mobile-apple-hint"
              @click="applePage = 1"
            >
              <IconLucideChevronsLeft class="size-4" />
              <span>左滑查看歌词</span>
            </button>
            <div v-else class="mobile-apple-hint is-muted">
              <IconLucideMusic2 class="size-4" />
              <span>暂无歌词，播放其他歌曲试试</span>
            </div>
          </div>

          <div class="mobile-apple-footer" @mouseenter="onBarEnter" @mouseleave="onBarLeave">
            <div v-if="applePageCount > 1" class="mobile-apple-dots">
              <button
                type="button"
                class="mobile-apple-dot"
                :class="{ active: applePage === 0 }"
                aria-label="封面"
                @click="applePage = 0"
              />
              <button
                type="button"
                class="mobile-apple-dot"
                :class="{ active: applePage === 1 }"
                aria-label="歌词"
                @click="applePage = 1"
              />
            </div>
            <div class="mobile-apple-footer-actions">
              <SButton
                v-if="hasLyric"
                type="cover"
                variant="text"
                size="auto"
                class="opacity-45"
                :aria-label="t('player.lyricToggle')"
                @click="applePage = 1"
              >
                <IconLucideTextQuote class="size-8" />
              </SButton>
              <SButton
                v-if="!status.fmMode"
                type="cover"
                variant="text"
                size="auto"
                class="opacity-45"
                @click="status.fullQueueOpen = !status.fullQueueOpen"
              >
                <IconSpAmPlaylistActive v-if="status.fullQueueOpen" class="size-8" />
                <IconSpAmPlaylist v-else class="size-8" />
              </SButton>
            </div>
          </div>
        </section>

        <section
          class="mobile-apple-page mobile-apple-lyrics"
          :class="{ 'is-active': applePage === 1 }"
          :aria-hidden="applePage !== 1"
        >
          <div class="mobile-apple-lyric-head">
            <div class="mobile-apple-mini-cover">
              <PlayerCover class="size-full" />
            </div>
            <div class="min-w-0 flex-1">
              <div class="mobile-apple-mini-title truncate">{{ displayTrack?.title }}</div>
              <div class="mobile-apple-mini-artist truncate">
                {{ displayTrack?.artists?.map((artist) => artist.name).join(" / ") || t("playlist.unknownArtist") }}
              </div>
            </div>
            <SButton
              v-if="displayTrack?.source !== 'plugin'"
              type="cover"
              variant="ghost"
              circle
              :size="36"
              :disabled="!displayTrack || !fav.isSupported(displayTrack)"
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
          <div class="mobile-apple-lyric-body">
            <PlayerLyric
              v-if="applePage === 1 && hasLyric"
              :visible="true"
              :align-position="0.36"
            />
          </div>
          <div v-if="applePageCount > 1" class="mobile-apple-dots is-floating">
            <button
              type="button"
              class="mobile-apple-dot"
              :class="{ active: applePage === 0 }"
              aria-label="封面"
              @click="applePage = 0"
            />
            <button
              type="button"
              class="mobile-apple-dot"
              :class="{ active: applePage === 1 }"
              aria-label="歌词"
              @click="applePage = 1"
            />
          </div>
        </section>
      </div>

      <!-- 经典默认：按旧版 Android 端的信息页 / 歌词页双页重排 -->
      <MobileClassicLayout v-else />
    </div>

    <MobileBottomBar v-if="variant === 'fullCover' || variant === 'fullLyric'" />
  </div>
</template>

<style scoped>
.mobile-player {
  position: absolute;
  inset: 0;
  overflow: hidden;
  color: rgb(var(--s-cover));
}

.mobile-player-body {
  position: absolute;
  /* 顶栏高度 + 状态栏安全区（沉浸式下状态栏隐藏时安全区只剩刘海高度） */
  top: calc(56px + var(--sai-top, env(safe-area-inset-top, 0px)));
  right: 0;
  bottom: 0;
  left: 0;
  display: flex;
  flex-direction: column;
  min-height: 0;
  padding-bottom: 122px;
}

/* 经典布局改用旧版双页结构，自带完整底栏 */
.mobile-player-body.mobile-body-classic {
  padding-bottom: 0;
}

/* 苹果布局自带控制区，不需要给底部播放条留位置 */
.mobile-player-body.mobile-body-apple {
  padding-bottom: 0;
}

.mobile-queue {
  flex: 1;
  min-height: 0;
  padding: 4px 12px 8px;
}

.mobile-lyric {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
  width: 100%;
  overflow: hidden;
}

/* 经典默认 */
.mobile-classic {
  display: flex;
  flex: 1;
  flex-direction: column;
  align-items: center;
  min-height: 0;
  padding: 6px 18px 0;
}

.mobile-classic.no-lyric {
  justify-content: center;
  padding-bottom: 12px;
}

.mobile-cover {
  width: min(58vw, 30vh);
  aspect-ratio: 1;
  flex: 0 0 auto;
  overflow: hidden;
  border-radius: 24px;
  box-shadow: 0 16px 40px rgb(0 0 0 / 28%);
}

.mobile-data {
  flex: 0 0 auto;
  width: 100%;
  margin-top: 12px;
}

.mobile-data :deep(.player-data) {
  align-items: center;
  padding-right: 0;
  padding-left: 0;
  text-align: center;
}

/* 全屏封面 */
.mobile-fullcover {
  position: relative;
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.mobile-fullcover-bg {
  position: absolute;
  inset: 0;
  filter: brightness(0.82) saturate(1.05);
}

.mobile-fullcover-bg :deep([data-player-cover="full"]) {
  width: 100%;
  height: 100%;
}

.mobile-fullcover-bg :deep(img),
.mobile-fullcover-bg :deep(video) {
  object-fit: cover;
}

.mobile-fullcover-scrim {
  position: absolute;
  inset: 0;
  background:
    linear-gradient(
      180deg,
      rgb(0 0 0 / 52%) 0%,
      rgb(0 0 0 / 26%) 24%,
      rgb(0 0 0 / 62%) 54%,
      rgb(0 0 0 / 92%) 80%,
      rgb(0 0 0 / 98%) 100%
    );
}

.mobile-fullcover-content {
  position: relative;
  z-index: 1;
  display: flex;
  flex-direction: column;
  height: 100%;
  padding: clamp(140px, 28vh, 260px) 18px 0;
}

.mobile-fullcover-content :deep(.player-data) {
  text-shadow: 0 1px 14px rgb(0 0 0 / 65%);
}

/* 全屏歌词 */
.mobile-fullyric {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
  padding: 4px 20px 0;
}

.mobile-fullyric-head {
  flex: 0 0 auto;
  padding-bottom: 8px;
}

/* AM 风格：两页式，封面控制页与完整歌词页 */
.mobile-apple {
  position: relative;
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.mobile-apple-page {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  min-height: 0;
  padding: 2px 20px 0;
  opacity: 0;
  pointer-events: none;
  transition:
    transform 0.34s cubic-bezier(0.22, 1, 0.36, 1),
    opacity 0.28s ease;
}

.mobile-apple-page.is-active {
  opacity: 1;
  pointer-events: auto;
}

.mobile-apple-info {
  transform: translateX(-16%);
}

.mobile-apple-info.is-active {
  transform: translateX(0);
}

.mobile-apple-lyrics {
  transform: translateX(100%);
  padding: 8px 18px 0;
}

.mobile-apple-lyrics.is-active {
  transform: translateX(0);
}

.mobile-apple-cover {
  width: min(56vw, 27vh);
  aspect-ratio: 1;
  margin: 0 auto;
  flex: 0 0 auto;
  overflow: hidden;
  border-radius: 14px;
  box-shadow: 0 16px 40px rgb(0 0 0 / 30%);
}

.mobile-apple-controls {
  width: 100%;
  max-width: 380px;
  flex: 0 0 auto;
  margin: 1.6vh auto 0;
}

/* 控制区以下全部交给内容区，不再留大块空白 */
.mobile-apple-fill {
  display: flex;
  flex: 1 1 auto;
  flex-direction: column;
  justify-content: center;
  gap: 9px;
  width: 100%;
  max-width: 380px;
  min-height: 0;
  margin: 0 auto;
  padding: 10px 0 2px;
}

.mobile-apple-now-card {
  display: flex;
  flex: 1 1 auto;
  flex-direction: column;
  justify-content: center;
  min-height: 0;
  padding: 14px 16px 12px;
  border: 1px solid rgb(var(--s-cover) / 0.1);
  border-radius: 18px;
  background:
    radial-gradient(120% 160% at 0% 0%, rgb(var(--s-cover) / 0.1), transparent 62%),
    rgb(var(--s-cover) / 0.055);
  box-shadow: inset 0 1px 0 rgb(var(--s-cover) / 0.06);
  backdrop-filter: blur(18px);
  -webkit-backdrop-filter: blur(18px);
}

.mobile-apple-eyebrow {
  display: block;
  margin-bottom: 6px;
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.16em;
  color: rgb(var(--s-cover) / 0.42);
}

.mobile-apple-current-lyric {
  display: -webkit-box;
  overflow: hidden;
  margin: 0;
  font-size: clamp(17px, 4.4vw, 22px);
  font-weight: 600;
  line-height: 1.4;
  letter-spacing: -0.01em;
  color: rgb(var(--s-cover) / 0.92);
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}

.mobile-apple-no-lyric {
  display: flex;
  align-items: center;
  gap: 10px;
  min-height: 34px;
  color: rgb(var(--s-cover) / 0.6);
}

.mobile-apple-no-lyric-title {
  font-size: 14px;
  font-weight: 600;
  line-height: 1.3;
  color: rgb(var(--s-cover) / 0.78);
}

.mobile-apple-no-lyric-sub {
  margin-top: 2px;
  font-size: 11px;
  line-height: 1.35;
  color: rgb(var(--s-cover) / 0.4);
}

/* 静态波形，给无歌词时一个不喧宾夺主的视觉填充 */
.mobile-apple-wave {
  display: flex;
  align-items: flex-end;
  gap: 3px;
  height: 24px;
  margin-top: 9px;
  opacity: 0.32;
  pointer-events: none;
}

.mobile-apple-wave > i {
  width: 3px;
  height: 20%;
  border-radius: 999px;
  background: rgb(var(--s-cover));
  animation: mobile-apple-wave 1.25s ease-in-out infinite alternate;
}

.mobile-apple-wave > i:nth-child(3n) {
  animation-delay: -0.32s;
}
.mobile-apple-wave > i:nth-child(3n + 1) {
  animation-delay: -0.64s;
}
.mobile-apple-wave > i:nth-child(4n) {
  height: 52%;
}
.mobile-apple-wave > i:nth-child(5n) {
  height: 82%;
}
.mobile-apple-wave > i:nth-child(7n) {
  height: 36%;
}
.mobile-apple-wave > i:nth-child(2n) {
  height: 66%;
}

@keyframes mobile-apple-wave {
  from {
    transform: scaleY(0.35);
  }
  to {
    transform: scaleY(1);
  }
}

@media (prefers-reduced-motion: reduce) {
  .mobile-apple-wave > i {
    animation: none;
  }
}

.mobile-apple-meta-row {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  justify-content: center;
  width: 100%;
}

.mobile-apple-chip {
  max-width: 100%;
  overflow: hidden;
  padding: 4px 8px;
  border: 1px solid rgb(var(--s-cover) / 0.08);
  border-radius: 999px;
  background: rgb(var(--s-cover) / 0.045);
  color: rgb(var(--s-cover) / 0.5);
  font-size: 10px;
  line-height: 1.2;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mobile-apple-hint {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
  margin: 0 auto;
  padding: 4px 10px;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: rgb(var(--s-cover) / 0.44);
  font-size: 11px;
  font-weight: 500;
  line-height: 1.3;
}

.mobile-apple-hint:not(.is-muted):active {
  background: rgb(var(--s-cover) / 0.08);
}

.mobile-apple-hint.is-muted {
  color: rgb(var(--s-cover) / 0.3);
}

.mobile-apple-footer {
  position: relative;
  z-index: 3;
  display: flex;
  flex: 0 0 auto;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
  max-width: 380px;
  margin: 0 auto;
  padding: 2px 0 calc(4px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
}

.mobile-apple-footer-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-left: auto;
}

.mobile-apple-dots {
  display: flex;
  align-items: center;
  gap: 6px;
  z-index: 5;
}

.mobile-apple-dots.is-floating {
  position: absolute;
  left: 50%;
  bottom: calc(10px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
  transform: translateX(-50%);
}

.mobile-apple-dot {
  width: 6px;
  height: 6px;
  padding: 0;
  border: 0;
  border-radius: 999px;
  background: rgb(var(--s-cover) / 0.26);
  transition:
    width 0.25s,
    background-color 0.25s;
}

.mobile-apple-dot.active {
  width: 18px;
  background: rgb(var(--s-primary));
}

.mobile-apple-lyric-head {
  display: flex;
  flex: 0 0 auto;
  align-items: center;
  gap: 10px;
  padding: 8px 10px;
  border: 1px solid rgb(var(--s-cover) / 0.08);
  border-radius: 18px;
  background: rgb(var(--s-cover) / 0.055);
  backdrop-filter: blur(18px);
  -webkit-backdrop-filter: blur(18px);
}

.mobile-apple-mini-cover {
  width: 46px;
  height: 46px;
  flex: none;
  overflow: hidden;
  border-radius: 11px;
  box-shadow: 0 6px 18px rgb(0 0 0 / 0.24);
}

.mobile-apple-mini-title {
  font-size: 15px;
  font-weight: 600;
  line-height: 1.3;
}

.mobile-apple-mini-artist {
  margin-top: 1px;
  color: rgb(var(--s-cover) / 0.5);
  font-size: 11.5px;
  line-height: 1.4;
}

.mobile-apple-lyric-body {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
  padding-bottom: 30px;
}

.mobile-apple-lyric-body :deep(.mobile-lyric),
.mobile-apple-lyric-body :deep(.player-lyric) {
  height: 100%;
}

.mobile-apple-lyric-body :deep(.lyric-area) {
  font-size: clamp(20px, 5.4vw, 28px) !important;
}

/* 短屏收一档，保证封面、控制区、信息区都不溢出 */
@media (max-height: 760px) {
  .mobile-apple-page {
    padding-left: 16px;
    padding-right: 16px;
  }

  .mobile-apple-cover {
    width: min(50vw, 24vh);
  }

  .mobile-apple-controls {
    margin-top: 1vh;
  }

  .mobile-apple-fill {
    gap: 6px;
    padding-top: 6px;
  }

  .mobile-apple-wave {
    display: none;
  }

  .mobile-apple-meta-row {
    display: none;
  }
}

.mobile-fade-enter-active,
.mobile-fade-leave-active {
  transition: opacity 0.25s ease;
}

.mobile-fade-enter-from,
.mobile-fade-leave-to {
  opacity: 0;
}

/* 歌词字号在竖屏收一档，避免日文长句逐字换行 */
.mobile-lyric > div,
.mobile-apple-lyric-body > div {
  font-size: clamp(20px, 5.4vw, 28px) !important;
}

.mobile-lyric :deep(.lyric-area),
.mobile-apple-lyric-body :deep(.lyric-area) {
  font-size: clamp(20px, 5.4vw, 28px);
}

/* 队列面板在竖屏不再为右侧留 80px 空白 */
.mobile-queue :deep(.pr-20) {
  padding-right: 8px;
}
</style>
