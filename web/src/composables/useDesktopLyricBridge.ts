import { useMediaStore } from "@/stores/media";
import { useSettingsStore } from "@/stores/settings";
import { useStatusStore } from "@/stores/status";
import { send } from "@/platform/bridge";

/**
 * 把当前歌曲与歌词推给安卓悬浮歌词窗口。
 *
 * 原生层自己按时间轴滚动，这里只在歌词/歌曲变化、播放状态变化时同步，
 * 播放进度按约 1 秒一次的频率校准，避免 WebView 被后台节流后歌词停住。
 */
export const useDesktopLyricBridge = (): void => {
  const media = useMediaStore();
  const settings = useSettingsStore();
  const status = useStatusStore();

  const buildPayload = (): Record<string, unknown> => {
    const track = media.track;
    const artist =
      track?.artists
        ?.map((item) => item?.name)
        .filter(Boolean)
        .join(" / ") ?? "";

    const lines = media.parsedLyric
      .filter((line) => !line.isBG)
      .map((line) => {
        const original = line.words?.map((word) => word.word).join("") ?? "";
        const translation = line.translatedLyric ?? "";
        return {
          time: Math.max(0, Math.round(line.startTime)),
          text: (original || translation).trim(),
          translation: original ? translation : "",
        };
      })
      .filter((line) => line.text.length > 0);

    return {
      song: track?.title ?? "",
      artist,
      lines,
      position: Math.max(0, Math.round(status.position + status.lyricOffsetMs)),
      playing: status.isPlaying,
    };
  };

  const push = (): void => {
    if (!settings.isDesktopLyricOpen) return;
    send("desktopLyric:update", buildPayload());
  };

  watch(
    () => [
      media.parsedLyric,
      media.track,
      settings.isDesktopLyricOpen,
      settings.system.desktopLyric.showTranslation,
      settings.system.desktopLyric.doubleLine,
    ],
    push,
    { immediate: true },
  );

  watch(
    () => status.isPlaying,
    () => push(),
  );

  let lastPositionAt = 0;
  watch(
    () => status.position,
    (position) => {
      if (!settings.isDesktopLyricOpen) return;
      const now = Date.now();
      if (now - lastPositionAt < 900) return;
      lastPositionAt = now;
      send("desktopLyric:playback", Math.max(0, position + status.lyricOffsetMs), status.isPlaying);
    },
  );
};
