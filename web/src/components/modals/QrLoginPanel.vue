<script setup lang="ts">
import { renderSVG } from "uqr";
import type { QrLoginAdapter, QrLoginState } from "@/apis/login/platform";

const props = defineProps<{ active: boolean; adapter: QrLoginAdapter }>();
const emit = defineEmits<{ success: [] }>();
const { t } = useI18n();

const qrUrl = ref("");
const key = ref("");
const state = ref<QrLoginState>("waiting");
const nickname = ref("");
const avatarUrl = ref("");
const refreshing = ref(false);
const notice = ref("");

const tip = computed(() => {
  if (notice.value) return notice.value;
  if (state.value === "expired") return t("login.qrTipExpired");
  if (state.value === "scanned") return t("login.qrTipScanned");
  if (state.value === "success") return t("login.qrTipDone");
  return t("login.qrTipWaiting");
});

const refresh = async (): Promise<void> => {
  if (refreshing.value) return;
  refreshing.value = true;
  pause();
  notice.value = "";
  if (state.value !== "expired") qrUrl.value = "";
  nickname.value = "";
  avatarUrl.value = "";
  try {
    const result = await props.adapter.create();
    key.value = result.key;
    if (result.content.startsWith("data:image/") || result.content.startsWith("blob:")) {
      qrUrl.value = result.content;
    } else {
      const svg = renderSVG(result.content, {
        ecc: "H",
        border: 0,
        pixelSize: 8,
        whiteColor: "#ffffff",
        blackColor: "#000000",
      });
      qrUrl.value = `data:image/svg+xml;utf8,${encodeURIComponent(svg)}`;
    }
    state.value = "waiting";
    if (props.active) resume();
  } catch (err) {
    console.warn("[login] 二维码生成失败:", err);
    notice.value = t("login.qrTipUnknown");
    state.value = "expired";
  } finally {
    refreshing.value = false;
  }
};

const poll = async (): Promise<void> => {
  if (!key.value) return;
  try {
    const result = await props.adapter.check(key.value);
    state.value = result.state;
    nickname.value = result.nickname ?? nickname.value;
    avatarUrl.value = result.avatarUrl ?? avatarUrl.value;
    if (result.state === "expired") {
      pause();
      await refresh();
      return;
    }
    if (result.state === "success") {
      pause();
      emit("success");
    }
  } catch (err) {
    pause();
    notice.value =
      (err as { code?: number }).code === 8821
        ? t("login.qrTipRisk")
        : t("login.qrTipUnknown");
  }
};

const { pause, resume } = useIntervalFn(poll, 1500, { immediate: false });

watch(
  () => props.active,
  (active) => {
    if (active) void refresh();
    else pause();
  },
  { immediate: true },
);

onBeforeUnmount(pause);

defineExpose({ pause, resume, refresh });
</script>

<template>
  <div class="flex flex-col items-center gap-3">
    <div
      class="relative size-52 rounded-[22px] bg-white p-3.5 border border-solid border-on-surface/10 shadow-sm overflow-hidden"
    >
      <img
        v-if="qrUrl"
        :src="qrUrl"
        alt="QR"
        :class="[
          'size-full',
          state === 'scanned' && (avatarUrl || nickname) && 'opacity-30 blur-4',
          state === 'expired' && 'opacity-30',
        ]"
      />
      <SLoading v-else-if="!notice" class="absolute inset-0 m-auto size-6 text-gray-400" />
      <Transition name="fade">
        <div
          v-if="state === 'scanned' && (avatarUrl || nickname)"
          class="absolute inset-0 flex flex-col items-center justify-center gap-1.5"
        >
          <img
            v-if="avatarUrl"
            :src="avatarUrl"
            alt="avatar"
            class="size-14 rounded-full object-cover ring-2 ring-white/70"
          />
          <div v-if="nickname" class="text-xs font-semibold text-gray-900">{{ nickname }}</div>
        </div>
      </Transition>
      <div
        v-if="state === 'expired'"
        class="absolute inset-0 flex flex-col items-center justify-center gap-2 bg-white/82 text-xs font-medium text-gray-700"
      >
        <SLoading v-if="!notice" class="size-5" />
        <template v-else>
          <span>{{ notice }}</span>
          <button
            type="button"
            class="rounded-full bg-gray-900 px-3.5 py-1.5 text-[11px] font-semibold text-white"
            @click="refresh"
          >
            重新加载
          </button>
        </template>
      </div>
    </div>
    <div class="text-xs text-on-surface-variant">{{ tip }}</div>
  </div>
</template>
