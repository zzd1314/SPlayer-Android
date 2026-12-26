<script setup lang="ts">
import type { PlayerLayout } from "@/types/settings";
import { useStatusStore } from "@/stores/status";
import { useMediaStore } from "@/stores/media";
import { useFavorite } from "@/composables/useFavorite";
import { setPlayerExpanded } from "@/services/playerTransition";
import { formatTime } from "@/utils/time";
import { getQualityLabel } from "@/utils/quality";
import { getWordSweepProgress, type LyricLine } from "lyric-kit";
import { usePlaybackTime } from "@/composables/usePlaybackTime";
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
/** 全屏封面的模糊延续背景：优先高清封面，保证下半屏与上半封面色调一致 */
const fullCoverAmbientStyle = computed(() => {
  const src = displayTrack.value?.coverOriginal || displayTrack.value?.cover;
  return src ? { backgroundImage: `url("${src}")` } : {};
});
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

/** 读取歌词行文本，兼容逐字歌词与翻译行 */
const lyricLineText = (line?: LyricLine | null): string => {
  if (!line) return "";
  const words = line.words?.map((word) => word.word).join("")?.trim();
  return words || (line.translatedLyric ?? "").trim();
};

interface ApplePreviewWord {
  word: string;
  startTime: number;
  endTime: number;
}

/** 把整句单词拆成适合逐字扫动的短片段（汉字逐字、英文按词），时间按字数比例分摊 */
const splitAppleWordChunks = (word: {
  word?: string;
  startTime?: number;
  endTime?: number;
}): ApplePreviewWord[] => {
  const text = word.word ?? "";
  if (!text) return [];
  const startTime = Number(word.startTime) || 0;
  const endTime = Number(word.endTime) || 0;
  const segments =
    text.match(
      /[\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]|[A-Za-z0-9\u00c0-\u024f''’_-]+|\s+|[^\s]/g,
    ) ?? [text];
  const hasTiming = endTime > startTime;
  const totalLength = segments.reduce((sum, segment) => sum + segment.length, 0) || 1;
  let cursor = 0;
  return segments.map((segment) => {
    const segmentStart = hasTiming ? startTime + ((endTime - startTime) * cursor) / totalLength : startTime;
    cursor += segment.length;
    const segmentEnd = hasTiming ? startTime + ((endTime - startTime) * cursor) / totalLength : endTime;
    return { word: segment, startTime: segmentStart, endTime: segmentEnd };
  });
};

/** 当前歌曲可用于歌词预览的歌词（过滤背景人声与空行，保留原始行与逐字时间） */
const applePreviewLines = computed(() =>
  media.parsedLyric
    .map((line, index) => ({
      index,
      text: lyricLineText(line),
      isBG: !!line.isBG,
      startTime: Number(line.startTime) || 0,
      endTime: Number(line.endTime) || 0,
      words: (line.words ?? []).flatMap((word) => splitAppleWordChunks(word)),
    }))
    .filter((line) => !line.isBG && line.text),
);

/** 当前歌词在三行预览中的位置；前奏尚未进入第一句时从第一句开始 */
const applePreviewPosition = computed(() => {
  const lines = applePreviewLines.value;
  if (!lines.length) return -1;
  const active = media.lyricIndex;
  if (active >= 0) {
    const exact = lines.findIndex((line) => line.index === active);
    if (exact !== -1) return exact;
    for (let i = lines.length - 1; i >= 0; i -= 1) {
      if (lines[i].index <= active) return i;
    }
  }
  return 0;
});

/** 当前句与前后各 3 句上下文（共 7 行），使用 AMLL 同一份解析歌词与播放同步索引 */
const APPLE_LYRIC_RADIUS = 3;
const appleLyricContext = computed(() => {
  const lines = applePreviewLines.value;
  const position = applePreviewPosition.value;
  const line = position >= 0 ? lines[position] : null;
  if (!line) return null;
  const slots: {
    offset: number;
    distance: number;
    role: "prev" | "current" | "next";
    text: string;
    key: number;
    startTime: number;
    endTime: number;
    words: { word: string; startTime: number; endTime: number }[];
  }[] = [];
  for (let offset = -APPLE_LYRIC_RADIUS; offset <= APPLE_LYRIC_RADIUS; offset += 1) {
    const virtualIndex = position + offset;
    const target = lines[virtualIndex];
    const rawWords = target
      ? target.words.length
        ? target.words
        : splitAppleWordChunks({
            word: target.text,
            startTime: target.startTime,
            endTime: target.endTime,
          })
      : [];
    slots.push({
      offset,
      distance: Math.abs(offset),
      role: offset === 0 ? "current" : offset < 0 ? "prev" : "next",
      text: target?.text ?? "",
      // 用绝对歌词行下标做 key，切句时复用同一 DOM 节点并触发 TransitionGroup 滚动
      key: virtualIndex,
      startTime: target?.startTime ?? 0,
      endTime: target?.endTime ?? 0,
      words: rawWords.map((word) => ({
        word: word.word ?? "",
        startTime: Number(word.startTime) || 0,
        endTime: Number(word.endTime) || 0,
      })),
    });
  }
  return {
    slots,
    position,
    current: line.text,
    key: `${media.track?.id ?? "track"}:${line.index}:${position}`,
  };
});

const appleStageRef = ref<HTMLElement | null>(null);
const appleCurrentLine = computed(
  () => appleLyricContext.value?.slots[APPLE_LYRIC_RADIUS] ?? null,
);
/** 指示歌词滚动方向，决定旧句从顶部还是底部淡出 */
const appleFlowDirection = ref<"forward" | "backward">("forward");
let appleLastPosition = -1;
watch(
  () => appleLyricContext.value?.position ?? -1,
  (position) => {
    if (position < 0) {
      appleLastPosition = -1;
      appleFlowDirection.value = "forward";
      return;
    }
    if (appleLastPosition >= 0 && position !== appleLastPosition) {
      appleFlowDirection.value = position > appleLastPosition ? "forward" : "backward";
    }
    appleLastPosition = position;
  },
  { flush: "sync" },
);

let appleWordEls: HTMLElement[] = [];
let appleWordLineKey = Number.NaN;
let appleWordFillCache: number[] = [];
let appleWordDomLineKey = Number.NaN;

/** 计算当前歌词的逐字扫动进度（与 AMLL / 播放条共用 lyric-kit 的同一个同步算法） */
const updateAppleKaraoke = (nowMs?: number): void => {
  const line = appleCurrentLine.value;
  const stage = appleStageRef.value;
  if (!line || !stage) return;

  if (
    appleWordLineKey !== line.key ||
    appleWordDomLineKey !== line.key ||
    !appleWordEls.length ||
    !appleWordEls[0] ||
    !stage.contains(appleWordEls[0])
  ) {
    const lineEl = stage.querySelector<HTMLElement>(`[data-line-key="${line.key}"]`);
    appleWordEls = lineEl
      ? Array.from(lineEl.querySelectorAll<HTMLElement>(".apple-word"))
      : [];
    if (appleWordEls.length) {
      appleWordLineKey = line.key;
      appleWordFillCache = [];
      appleWordDomLineKey = line.key;
    }
  }
  if (!appleWordEls.length) return;

  const baseTime =
    status.isPlaying && typeof nowMs === "number" && nowMs > 0
      ? nowMs
      : status.position || nowMs || 0;
  const time = baseTime + (Number.isFinite(status.lyricOffsetMs) ? status.lyricOffsetMs : 0);
  const hasKnownDuration = trackDuration.value > 0;
  const hasLineTiming = line.endTime > line.startTime;

  for (let i = 0; i < appleWordEls.length; i += 1) {
    const word = line.words[i];
    if (!word) continue;
    const timing =
      word.endTime > word.startTime
        ? word
        : hasLineTiming
          ? { startTime: line.startTime, endTime: line.endTime }
          : null;
    const progress =
      hasKnownDuration && timing
        ? getWordSweepProgress(timing, line.startTime, time)
        : 1;
    if (
      appleWordFillCache[i] === undefined ||
      Math.abs((appleWordFillCache[i] ?? -1) - progress) > 0.004
    ) {
      appleWordFillCache[i] = progress;
      appleWordEls[i]?.style.setProperty("--apple-word-fill", progress.toFixed(3));
    }
  }
};

const { start: startAppleTick, stop: stopAppleTick } = usePlaybackTime((currentMs) => {
  updateAppleKaraoke(currentMs);
});

// 仅在 Apple 封面页可见且正在播放时运行逐字 RAF，收起播放器/切到歌词页/暂停时停掉
const appleKaraokeActive = computed(
  () =>
    props.variant === "apple" &&
    applePage.value === 0 &&
    status.isPlayerExpanded &&
    status.isPlaying,
);
watch(
  appleKaraokeActive,
  (active) => {
    if (active) startAppleTick();
    else stopAppleTick();
  },
  { immediate: true },
);

watch(
  () => [
    appleLyricContext.value?.key,
    status.position,
    status.isPlaying,
    status.lyricOffsetMs,
    applePage.value,
    props.variant,
  ],
  async () => {
    await nextTick();
    appleWordDomLineKey = Number.NaN;
    appleWordLineKey = Number.NaN;
    appleWordEls = [];
    appleWordFillCache = [];
    updateAppleKaraoke();
  },
  { flush: "post" },
);

const openAppleLyricPage = (): void => {
  if (hasLyric.value) applePage.value = 1;
};

const applePageRef = shallowRef<HTMLElement | null>(null);
let appleSwipeBlocked = false;
let appleDragStartPage = 0;

const clearAppleDrag = (): void => {
  const el = applePageRef.value;
  if (!el) return;
  el.classList.remove("is-dragging");
  el.style.removeProperty("--apple-gesture-x");
  el.style.removeProperty("--apple-drag-p");
};

const { lengthX, lengthY } = useSwipe(applePageRef, {
  threshold: 12,
  onSwipeStart(event) {
    const target = event.target as HTMLElement | null;
    appleSwipeBlocked = !!target?.closest(
      "input, [role='slider'], .s-slider, button, a, .s-dropdown-menu",
    );
    appleDragStartPage = applePage.value;
    clearAppleDrag();
  },
  onSwipe() {
    const el = applePageRef.value;
    if (appleSwipeBlocked || !el || applePageCount.value < 2) return;
    // 只接管清晰的横向手势，纵向列表滚动和斜向误触交还给页面
    if (Math.abs(lengthY.value) > Math.abs(lengthX.value) * 0.88) return;
    const dx = lengthX.value;
    if (appleDragStartPage === 0 && dx <= 0) return;
    if (appleDragStartPage === 1 && dx >= 0) return;
    const width = el.clientWidth || 1;
    const offset = Math.max(-width, Math.min(width, dx));
    const progress =
      appleDragStartPage === 0
        ? offset / width
        : 1 + offset / width;
    el.style.setProperty("--apple-gesture-x", `${-offset}px`);
    el.style.setProperty("--apple-drag-p", `${Math.max(0, Math.min(1, progress))}`);
    el.classList.add("is-dragging");
  },
  onSwipeEnd(_event, direction) {
    const el = applePageRef.value;
    const dx = lengthX.value;
    const width = el?.clientWidth || 1;
    const horizontal =
      Math.abs(dx) >= Math.abs(lengthY.value) * 1.15;
    const dragged = !!el?.classList.contains("is-dragging");
    clearAppleDrag();
    if (appleSwipeBlocked) {
      appleSwipeBlocked = false;
      return;
    }
    if (!horizontal || applePageCount.value < 2) return;
    const threshold = Math.max(44, width * 0.2);
    if (
      appleDragStartPage === 0 &&
      applePage.value < applePageCount.value - 1 &&
      (dx > threshold || (dragged && dx > 24) || (direction === "left" && dx > 36))
    ) {
      applePage.value = 1;
    } else if (
      appleDragStartPage === 1 &&
      applePage.value > 0 &&
      (-dx > threshold || (dragged && dx < -24) || (direction === "right" && dx < -36))
    ) {
      applePage.value = 0;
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
          :size="44"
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
          :size="44"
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

      <!-- 全屏封面：上半高清封面，下半用同图模糊延续，信息与歌词落在模糊区 -->
      <div v-else-if="variant === 'fullCover'" class="mobile-fullcover">
        <div
          class="mobile-fullcover-ambient"
          :style="fullCoverAmbientStyle"
          aria-hidden="true"
        />
        <div class="mobile-fullcover-art">
          <PlayerCover class="size-full" />
        </div>
        <div class="mobile-fullcover-shade" aria-hidden="true" />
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

          <!-- 无歌词/三行歌词都垂直居中，卡片高度由内容决定，避免下半屏空洞 -->
          <div class="mobile-apple-fill">
            <div
              class="mobile-apple-now-card apple-lyric-preview"
              :class="{
                'is-empty': !appleLyricContext,
                'is-clickable': !!appleLyricContext,
              }"
              :role="appleLyricContext ? 'button' : undefined"
              :tabindex="appleLyricContext ? 0 : undefined"
              :aria-label="appleLyricContext ? '查看完整歌词' : undefined"
              @click="openAppleLyricPage"
              @keydown.enter.prevent="openAppleLyricPage"
              @keydown.space.prevent="openAppleLyricPage"
            >
              <template v-if="appleLyricContext">
                <div ref="appleStageRef" class="apple-lyric-stage">
                  <TransitionGroup
                    tag="div"
                    name="apple-lyric-flow"
                    class="apple-lyric-block"
                    :class="appleFlowDirection === 'forward' ? 'is-forward' : 'is-backward'"
                  >
                    <p
                      v-for="slot in appleLyricContext.slots"
                      :key="slot.key"
                      :data-line-key="slot.key"
                      class="apple-lyric-line"
                      :class="
                        slot.role === 'current'
                          ? 'apple-lyric-current'
                          : [
                              `apple-lyric-${slot.role}`,
                              `apple-lyric-d${slot.distance}`,
                              { 'apple-lyric-placeholder': !slot.text },
                            ]
                      "
                      :aria-hidden="slot.role !== 'current' ? 'true' : undefined"
                    >
                      <template v-if="slot.role === 'current'">
                        <span class="apple-lyric-current-text">
                          <template v-if="slot.words.length">
                            <span
                              v-for="(word, wordIndex) in slot.words"
                              :key="`${slot.key}-${wordIndex}`"
                              class="apple-word"
                              >{{ word.word }}</span
                            >
                          </template>
                          <template v-else>{{ slot.text || "\u00a0" }}</template>
                        </span>
                      </template>
                      <template v-else>{{ slot.text || "\u00a0" }}</template>
                    </p>
                  </TransitionGroup>
                </div>
              </template>

              <div v-else class="mobile-apple-no-lyric">
                <IconLucideMusic2 class="size-5 shrink-0 opacity-55" />
                <div class="min-w-0">
                  <div class="mobile-apple-no-lyric-title">
                    {{ t("player.lyricMatch.noLyric") }}
                  </div>
                  <div class="mobile-apple-no-lyric-sub">纯音乐，或歌词尚未收录</div>
                </div>
              </div>
            </div>

            <!-- 竖屏固定在音量条下方、底栏上方；横屏仍随歌词排在右栏 -->
            <div class="mobile-apple-fill-tail">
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
                @click="openAppleLyricPage"
              >
                <IconLucideChevronsLeft class="size-4" />
                <span>左滑查看歌词</span>
              </button>
              <div v-else class="mobile-apple-hint is-muted">
                <IconLucideMusic2 class="size-4" />
                <span>暂无歌词，播放其他歌曲试试</span>
              </div>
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
                class="opacity-55"
                :aria-label="t('player.lyricToggle')"
                @click="applePage = 1"
              >
                <IconLucideTextQuote class="size-6" />
              </SButton>
              <SButton
                v-if="!status.fmMode"
                type="cover"
                variant="text"
                size="auto"
                class="opacity-55"
                @click="status.fullQueueOpen = !status.fullQueueOpen"
              >
                <IconSpAmPlaylistActive v-if="status.fullQueueOpen" class="size-6" />
                <IconSpAmPlaylist v-else class="size-6" />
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
            <!-- 提前挂载歌词引擎，左滑进入时歌词已经对齐，不会出现空白/跳动 -->
            <PlayerLyric
              v-if="hasLyric"
              :visible="applePage === 1"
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
  padding-bottom: calc(140px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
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

/* 全屏封面：上半高清封面（从屏幕最顶端铺满到约半屏），下半用同图模糊延续，信息与歌词落在模糊区 */
.mobile-player-body.mobile-body-fullCover {
  top: 0;
  padding-bottom: 0;
}

.mobile-fullcover {
  position: relative;
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
  padding-bottom: calc(146px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
  overflow: hidden;
  isolation: isolate;
  background:
    radial-gradient(120% 70% at 50% 100%, rgb(var(--s-primary) / 0.22), transparent 66%),
    #0b0c10;
}

.mobile-fullcover-ambient {
  position: absolute;
  inset: -10%;
  z-index: 0;
  background-color: rgb(var(--s-primary) / 0.26);
  background-position: center;
  background-repeat: no-repeat;
  background-size: cover;
  filter: blur(26px) saturate(1.24) brightness(0.8);
  transform: translateZ(0);
}

.mobile-fullcover-art {
  position: relative;
  z-index: 1;
  width: 100%;
  height: clamp(260px, 50dvh, 600px);
  flex: 0 0 auto;
  overflow: hidden;
  /* 封面下缘柔和淡出，与下方模糊延续图无缝衔接：标题/歌手落在淡出带，歌词落在模糊区 */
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

.mobile-fullcover-art :deep([data-player-cover="full"]) {
  width: 100%;
  height: 100%;
}

/* 封面自身下缘压暗，避免封面底部的原图文字透到歌名/歌手下方形成重影 */
.mobile-fullcover-art::after {
  content: "";
  position: absolute;
  inset: 0;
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

.mobile-fullcover-art :deep(img),
.mobile-fullcover-art :deep(video) {
  object-fit: cover;
  object-position: center;
}

.mobile-fullcover-shade {
  position: absolute;
  inset: 0;
  z-index: 2;
  pointer-events: none;
  background:
    linear-gradient(
      180deg,
      rgb(0 0 0 / 32%) 0%,
      transparent 10%,
      transparent 24%,
      rgb(7 8 12 / 12%) 32%,
      rgb(7 8 12 / 36%) 38%,
      rgb(7 8 12 / 58%) 44%,
      rgb(7 8 12 / 62%) 52%,
      rgb(7 8 12 / 52%) 62%,
      rgb(7 8 12 / 52%) 78%,
      rgb(7 8 12 / 56%) 100%
    );
}

.mobile-fullcover-content {
  position: relative;
  z-index: 3;
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
  margin-top: clamp(-140px, -13dvh, -96px);
  padding: 0 20px;
}

.mobile-fullcover-content :deep(.player-data) {
  flex: 0 0 auto;
  text-shadow: 0 1px 14px rgb(0 0 0 / 65%);
}

.mobile-fullcover-content .mobile-lyric {
  flex: 1;
  min-height: 0;
  padding-top: 2px;
  -webkit-mask-image: linear-gradient(
    180deg,
    transparent 0,
    #000 26px,
    #000 calc(100% - 18px),
    transparent 100%
  );
  mask-image: linear-gradient(
    180deg,
    transparent 0,
    #000 26px,
    #000 calc(100% - 18px),
    transparent 100%
  );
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
  will-change: transform, opacity;
  backface-visibility: hidden;
  transition:
    transform 0.46s cubic-bezier(0.22, 0.82, 0.2, 1),
    opacity 0.3s ease-out;
}

.mobile-apple-page.is-active {
  opacity: 1;
  pointer-events: auto;
}

.mobile-apple-info {
  transform: translate3d(calc(-22% + var(--apple-gesture-x, 0px)), 0, 0) scale(0.985);
  transform-origin: 30% 50%;
}

.mobile-apple-info.is-active {
  transform: translate3d(var(--apple-gesture-x, 0px), 0, 0) scale(1);
}

/* 手势跟手拖动期间关闭过渡，松手后沿用页面过渡平滑吸附 */
.mobile-apple.is-dragging .mobile-apple-page {
  transition: none;
}

.mobile-apple.is-dragging .mobile-apple-info {
  /* 拖动时让封面页更快淡出，避免中段与歌词页文字叠加发虚 */
  opacity: clamp(0, calc(1 - var(--apple-drag-p, 0) * 1.7), 1);
}

.mobile-apple.is-dragging .mobile-apple-lyrics {
  opacity: clamp(0, calc(var(--apple-drag-p, 0) * 1.2), 1);
}

/* 竖屏：封面 → 歌词 → 控制区 → 底栏，整组内容在页面内垂直居中（横屏网格布局有单独覆盖） */
.mobile-apple-info > .mobile-apple-cover {
  order: 0;
}

.mobile-apple-info > .mobile-apple-fill {
  order: 1;
}

.mobile-apple-info > .mobile-apple-controls {
  order: 2;
}

.mobile-apple-info > .mobile-apple-footer {
  order: 3;
}

.mobile-apple-lyrics {
  transform: translate3d(calc(100% + var(--apple-gesture-x, 0px)), 0, 0);
  padding: 8px 18px 0;
}

.mobile-apple-lyrics.is-active {
  transform: translate3d(var(--apple-gesture-x, 0px), 0, 0);
}

.mobile-apple-cover {
  width: min(67vw, 31vh);
  aspect-ratio: 1;
  margin: auto auto 0;
  flex: 0 0 auto;
  overflow: hidden;
  border-radius: 14px;
  box-shadow: 0 16px 40px rgb(0 0 0 / 30%);
}

.mobile-apple-controls {
  width: 100%;
  max-width: 380px;
  flex: 0 0 auto;
  margin: 1.6vh auto auto;
}

/* 控制区以下全部交给内容区，不再留大块空白；竖屏按内容自然高度排布，避免把整组内容推到顶部 */
.mobile-apple-fill {
  display: flex;
  flex: 0 0 auto;
  flex-direction: column;
  justify-content: center;
  width: 100%;
  max-width: 380px;
  min-height: 0;
  margin: 0 auto;
  padding: 9px 0 0;
}

/* Apple Music 风格三行歌词预览：无卡片，仅歌词直接浮在背景上 */
.mobile-apple-now-card {
  position: relative;
  display: flex;
  flex: 0 1 auto;
  flex-direction: column;
  justify-content: center;
  width: 100%;
  min-height: 0;
  padding: 5px 12px 4px;
  overflow: hidden;
  border: 0;
  border-radius: 0;
  background: transparent;
  box-shadow: none;
  backdrop-filter: none;
  -webkit-backdrop-filter: none;
}

.mobile-apple-now-card.is-clickable {
  cursor: pointer;
  transition: opacity 0.16s ease;
  -webkit-tap-highlight-color: transparent;
}

.mobile-apple-now-card.is-clickable:active {
  opacity: 0.72;
}

.mobile-apple-now-card.is-empty {
  min-height: 0;
  padding: 10px 12px;
}

/* 三行歌词：上一句 / 当前句 / 下一句，当前句始终垂直居中 */
.apple-lyric-stage {
  display: grid;
  align-items: center;
  width: 100%;
  min-width: 0;
}

.apple-lyric-block {
  position: relative;
  display: flex;
  grid-area: 1 / 1;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: clamp(7px, 1.25dvh, 13px);
  width: 100%;
  min-width: 0;
  text-align: center;
}

.apple-lyric-line {
  width: 100%;
  margin: 0;
  overflow-wrap: anywhere;
  word-break: break-word;
}

.apple-lyric-prev,
.apple-lyric-next {
  display: block;
  overflow: hidden;
  font-size: clamp(14px, 3.6vw, 16px);
  font-weight: 500;
  line-height: 1.32;
  letter-spacing: 0.005em;
  color: rgb(var(--s-cover) / 0.48);
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 外侧歌词逐级淡出，保留上下文但不抢当前句权重 */
.apple-lyric-d2 {
  font-size: clamp(13px, 3.3vw, 15px);
  color: rgb(var(--s-cover) / 0.3);
}

.apple-lyric-d3 {
  font-size: clamp(12.5px, 3.1vw, 14px);
  color: rgb(var(--s-cover) / 0.18);
}

.apple-lyric-placeholder {
  visibility: hidden;
}

.apple-lyric-current {
  display: block;
  font-size: clamp(20px, 5.2vw, 22px);
  font-weight: 600;
  line-height: 1.32;
  letter-spacing: -0.01em;
  color: rgb(var(--s-cover) / 0.98);
  text-wrap: balance;
}

.apple-lyric-current-text {
  display: -webkit-box;
  width: 98.232%;
  margin: 0 auto;
  overflow: hidden;
  text-overflow: ellipsis;
  text-wrap: balance;
  transform: scale(1.018);
  transform-origin: center;
  transition: transform 0.42s cubic-bezier(0.22, 1, 0.36, 1);
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}

/* AMLL 风格逐字扫动：亮色从字左向右渐显，未唱部分保持低透明度 */
.apple-word {
  display: inline;
  color: transparent;
  background-image: linear-gradient(
    90deg,
    rgb(var(--s-cover) / 0.98) calc(var(--apple-word-fill, 1) * 108% - 4%),
    rgb(var(--s-cover) / 0.64) calc(var(--apple-word-fill, 1) * 108% + 2%)
  );
  background-clip: text;
  -webkit-background-clip: text;
  -webkit-text-fill-color: transparent;
}

/* 切句时整组歌词随当前句平滑滚动：共享行用 FLIP 位移，旧句淡出、新句淡入 */
.apple-lyric-flow-move {
  transition: transform 0.46s cubic-bezier(0.22, 1, 0.36, 1);
}

.apple-lyric-flow-enter-active,
.apple-lyric-flow-leave-active {
  transition:
    opacity 0.24s ease,
    transform 0.34s cubic-bezier(0.22, 1, 0.36, 1);
}

.apple-lyric-flow-enter-from {
  opacity: 0;
  transform: translateY(10px);
}

.apple-lyric-flow-leave-active {
  position: absolute;
  right: 0;
  left: 0;
  width: 100%;
}

.apple-lyric-block.is-forward .apple-lyric-flow-leave-active {
  top: 0;
}

.apple-lyric-block.is-backward .apple-lyric-flow-leave-active {
  bottom: 0;
}

.apple-lyric-flow-leave-to {
  opacity: 0;
}

.apple-lyric-block.is-forward .apple-lyric-flow-leave-to {
  transform: translateY(-10px);
}

.apple-lyric-block.is-backward .apple-lyric-flow-leave-to {
  transform: translateY(10px);
}

@media (prefers-reduced-motion: reduce) {
  .apple-lyric-flow-move,
  .apple-lyric-flow-enter-active,
  .apple-lyric-flow-leave-active,
  .apple-lyric-current-text {
    transition: none;
  }
}

.mobile-apple-no-lyric {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 10px;
  width: 100%;
  min-height: 34px;
  text-align: left;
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
  color: rgb(var(--s-cover) / 0.46);
}

/* 标签与左滑提示：竖屏移到底栏中部（左侧页码点、右侧功能按钮之间），水平居中 */
.mobile-apple-fill-tail {
  position: absolute;
  left: 50%;
  bottom: calc(4px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
  z-index: 4;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 3px;
  width: auto;
  max-width: min(220px, calc(100% - 176px));
  transform: translateX(-50%);
}

.mobile-apple-meta-row {
  display: flex;
  flex-wrap: nowrap;
  gap: 5px;
  justify-content: center;
  width: 100%;
  overflow: hidden;
}

.mobile-apple-chip {
  flex: 0 1 auto;
  min-width: 0;
  max-width: 100%;
  overflow: hidden;
  padding: 2px 7px;
  border: 1px solid rgb(var(--s-cover) / 0.1);
  border-radius: 999px;
  background: rgb(var(--s-cover) / 0.05);
  color: rgb(var(--s-cover) / 0.56);
  font-size: 10px;
  line-height: 1.25;
  letter-spacing: 0.01em;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mobile-apple-hint {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 3px;
  min-height: 22px;
  margin: 0 auto;
  padding: 1px 8px;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: rgb(var(--s-cover) / 0.44);
  font-size: 11px;
  font-weight: 500;
  line-height: 1.3;
}

.mobile-apple-hint :deep(svg) {
  width: 14px;
  height: 14px;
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
  gap: 8px;
  width: auto;
  max-width: none;
  min-height: 50px;
  margin: 0 -16px 0 2px;
  padding: 2px 0 calc(4px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
}

.mobile-apple-footer-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-left: auto;
}

.mobile-apple-footer-actions :deep(.s-button),
.mobile-apple-lyric-head :deep(.s-button) {
  width: var(--ds-touch, 44px) !important;
  height: var(--ds-touch, 44px) !important;
  min-width: var(--ds-touch, 44px);
  min-height: var(--ds-touch, 44px);
}

.mobile-apple-footer-actions :deep(.s-button) {
  justify-content: center !important;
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
  background: rgb(var(--s-cover) / 0.075);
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
    padding-top: 4px;
  }

  .mobile-apple-now-card {
    min-height: 0;
    padding: 6px 12px 4px;
  }

  .mobile-apple-now-card.is-empty {
    min-height: 0;
    padding: 8px 12px;
  }

  .apple-lyric-block {
    gap: 10px;
  }

  .apple-lyric-current {
    font-size: clamp(19px, 4.8vw, 21px);
  }

  .mobile-apple-footer {
    margin-right: -8px;
  }

  .mobile-apple-meta-row {
    display: none;
  }
}

/* 竖屏短屏逐级收起最外侧歌词，保留当前句视觉中心并避免挤压控制区 */
@media (max-height: 760px) and (orientation: portrait) {
  .apple-lyric-d3 {
    display: none;
  }
}

@media (max-height: 680px) and (orientation: portrait) {
  .apple-lyric-d2 {
    display: none;
  }
}

@media (orientation: portrait) {
  .mobile-body-fullCover .mobile-queue {
    padding-top: calc(56px + var(--sai-top, env(safe-area-inset-top, 0px)));
  }

  /* AM 风格封面页：全部回到正常流，歌词预览自适应剩余高度，避免标签压住音量条、底栏被挤出屏幕 */
  .mobile-apple-info {
    padding: 0 18px;
  }

  .mobile-apple-fill {
    display: contents;
  }

  .mobile-apple-info .mobile-apple-cover {
    order: 0;
    width: min(67vw, 31dvh);
    margin: clamp(4px, 1.2vh, 12px) auto 0;
  }

  .mobile-apple-info .mobile-apple-now-card {
    order: 1;
    flex: 1 1 0;
    align-self: center;
    width: 100%;
    max-width: 380px;
    min-height: 0;
    margin: clamp(2px, 0.8vh, 8px) auto 0;
    padding: 6px 8px;
    overflow: hidden;
    -webkit-mask-image: linear-gradient(
      180deg,
      transparent 0,
      #000 12px,
      #000 calc(100% - 12px),
      transparent 100%
    );
    mask-image: linear-gradient(
      180deg,
      transparent 0,
      #000 12px,
      #000 calc(100% - 12px),
      transparent 100%
    );
  }

  .mobile-apple-info .mobile-apple-now-card.is-empty {
    padding: 8px;
  }

  .mobile-apple-info .mobile-apple-controls {
    order: 2;
    flex: 0 0 auto;
    margin: clamp(6px, 1.2vh, 14px) auto 0;
  }

  .mobile-apple-info .mobile-apple-fill-tail {
    position: static;
    order: 3;
    left: auto;
    bottom: auto;
    z-index: auto;
    align-self: center;
    width: 100%;
    max-width: 380px;
    margin: clamp(4px, 0.8vh, 8px) auto 0;
    transform: none;
    gap: 2px;
  }

  .mobile-apple-info .mobile-apple-meta-row {
    width: auto;
    max-width: 100%;
  }

  .mobile-apple-info .mobile-apple-hint {
    min-height: 24px;
    padding: 2px 8px;
  }

  .mobile-apple-info .mobile-apple-footer {
    order: 4;
    min-height: 46px;
    padding: 0 0 calc(4px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
  }
}

/* 常见 360~400dp 窄屏 / 792 高设备：略收封面并把歌词收成 5 行，底部控制与信息区完整可见 */
@media (orientation: portrait) and (max-height: 880px) {
  .mobile-apple-info .mobile-apple-cover {
    width: min(58vw, 27dvh);
  }

  .mobile-apple-info .apple-lyric-d3 {
    display: none;
  }
}

/* 手机横屏（矮屏）：四种布局都要完整可用，不能被压扁或溢出 */
@media (orientation: landscape) and (max-height: 540px) {
  .mobile-lyric > div,
  .mobile-apple-lyric-body > div,
  .mobile-lyric :deep(.lyric-area),
  .mobile-apple-lyric-body :deep(.lyric-area) {
    font-size: clamp(16px, 3.8vh, 22px) !important;
  }

  /* 全屏封面（横屏）：左侧高清封面、右侧模糊延续 + 信息歌词，矮屏也不挤压 */
  .mobile-player-body.mobile-body-fullCover {
    top: calc(56px + var(--sai-top, env(safe-area-inset-top, 0px)));
    padding-bottom: 140px;
  }

  .mobile-fullcover {
    display: grid;
    grid-template-columns: minmax(0, 38%) minmax(0, 1fr);
    grid-template-rows: minmax(0, 1fr);
    align-items: stretch;
    column-gap: clamp(18px, 3.5vw, 40px);
    padding: 6px clamp(18px, 4vw, 42px);
  }

  .mobile-fullcover-art {
    grid-column: 1;
    grid-row: 1;
    justify-self: center;
    width: auto;
    height: 100%;
    max-width: 100%;
    max-height: none;
    aspect-ratio: 1;
    border-radius: 16px;
    -webkit-mask-image: linear-gradient(
      to right,
      #000 0%,
      #000 86%,
      transparent 100%
    );
    mask-image: linear-gradient(to right, #000 0%, #000 86%, transparent 100%);
  }

  .mobile-fullcover-art::after {
    display: none;
  }

  .mobile-fullcover-shade {
    background:
      linear-gradient(
        180deg,
        rgb(0 0 0 / 12%) 0%,
        transparent 32%,
        rgb(0 0 0 / 48%) 100%
      );
  }

  .mobile-fullcover-content {
    grid-column: 2;
    grid-row: 1;
    display: flex;
    flex-direction: column;
    align-self: stretch;
    height: 100%;
    min-width: 0;
    margin-top: 0;
    padding: 0;
  }

  .mobile-fullcover-content > :deep(.player-data) {
    align-self: center;
    padding: 0;
  }

  .mobile-fullcover-content .mobile-lyric {
    flex: 1;
    align-self: stretch;
    height: auto;
    min-height: 0;
    padding-top: 2px;
  }

  /* 全屏歌词（横屏）：左侧歌曲信息、右侧整列歌词，避免矮屏歌词只剩两三行 */
  .mobile-fullyric {
    display: grid;
    grid-template-columns: minmax(0, 34%) minmax(0, 1fr);
    column-gap: clamp(20px, 3.5vw, 44px);
    align-items: center;
    padding: 0 clamp(24px, 4vw, 56px);
  }

  .mobile-fullyric-head {
    align-self: center;
    padding-bottom: 0;
  }

  .mobile-fullyric-head :deep(.player-data) {
    gap: 2px;
  }

  .mobile-fullyric .mobile-lyric {
    align-self: stretch;
    height: 100%;
    min-height: 0;
  }

  /* AM 风格封面页：横屏改为左右两栏，左侧封面+控制，右侧信息卡 */
  .mobile-apple-info {
    display: grid;
    grid-template-columns: minmax(0, 42%) minmax(0, 1fr);
    grid-template-rows: auto auto minmax(0, 1fr) auto;
    align-content: start;
    column-gap: clamp(18px, 4vw, 44px);
  }

  .mobile-apple-cover {
    grid-column: 1;
    grid-row: 1;
    width: min(24vh, 30vw);
    margin: 4px auto 0;
  }

  .mobile-apple-controls {
    grid-column: 1;
    grid-row: 2;
    align-self: start;
    width: 100%;
    max-width: 420px;
    margin: 8px 0 0;
  }

  .mobile-apple-fill {
    grid-column: 2;
    grid-row: 1 / 4;
    align-self: stretch;
    justify-content: center;
    gap: 6px;
    width: 100%;
    max-width: none;
    margin: 0;
    padding: 4px 0 8px;
  }

  /* 横屏恢复为歌词右栏内的正常流式排布 */
  .mobile-apple-fill-tail {
    position: static;
    left: auto;
    bottom: auto;
    z-index: auto;
    gap: 6px;
    width: 100%;
    max-width: none;
    transform: none;
  }

  .mobile-apple-footer {
    grid-column: 1 / -1;
    grid-row: 4;
    width: 100%;
    max-width: none;
    margin: 0;
  }

  /* 横屏压缩歌词区域高度，标签与提示保留但更紧凑 */
  .mobile-apple-now-card,
  .mobile-apple-now-card.is-empty {
    min-height: 0;
    padding: 14px 16px;
  }

  .apple-lyric-block {
    gap: 8px;
  }

  .apple-lyric-prev,
  .apple-lyric-next {
    font-size: 13px;
  }

  .apple-lyric-d2 {
    font-size: 12px;
  }

  .apple-lyric-d3 {
    font-size: 11px;
  }

  .apple-lyric-current {
    font-size: clamp(18px, 4.2vh, 21px);
  }

  .mobile-apple-meta-row {
    display: flex;
    gap: 4px;
  }

  .mobile-apple-chip {
    padding: 2px 7px;
    font-size: 9.5px;
  }

  .mobile-apple-hint {
    min-height: 32px;
    padding: 6px 10px;
    font-size: 10.5px;
  }

  /* AM 风格歌词页：收紧头部与底部，歌词区占满剩余高度 */
  .mobile-apple-lyrics {
    padding: 4px clamp(20px, 4vw, 40px) 0;
  }

  .mobile-apple-lyric-head {
    padding: 4px 10px;
    border-radius: 14px;
  }

  .mobile-apple-mini-cover {
    width: 38px;
    height: 38px;
    border-radius: 9px;
  }

  .mobile-apple-lyric-body {
    padding-bottom: 22px;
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
