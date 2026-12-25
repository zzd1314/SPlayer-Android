<script setup lang="ts">
import { useRoute, useRouter } from "vue-router";
import IconLucideHome from "~icons/lucide/home";
import IconLucideCompass from "~icons/lucide/compass";
import IconLucideStar from "~icons/lucide/star";
import IconLucideHistory from "~icons/lucide/history";

const route = useRoute();
const router = useRouter();

/** 与旧版 Android 端一致的四个一级入口 */
const tabs = [
  { key: "home", label: "推荐", path: "/", icon: IconLucideHome },
  { key: "discover", label: "发现", path: "/search", icon: IconLucideCompass },
  { key: "favorites", label: "收藏", path: "/favorites", icon: IconLucideStar },
  { key: "history", label: "最近", path: "/history", icon: IconLucideHistory },
] as const;

/** 当前激活项，详情页按所属分组回退 */
const activeKey = computed(() => {
  const name = String(route.name ?? "");
  if (name === "search") return "discover";
  if (name === "favorites" || name === "liked" || name === "collection") return "favorites";
  if (name === "history") return "history";
  return "home";
});

const go = (path: string): void => {
  if (route.path === path) return;
  void router.push(path);
};
</script>

<template>
  <nav class="mobile-tab-bar" aria-label="主导航" data-ui="mobile-tab-bar">
    <button
      v-for="tab in tabs"
      :key="tab.key"
      type="button"
      class="mobile-tab-item"
      :class="{ active: activeKey === tab.key }"
      :data-ui="`tab-${tab.key}`"
      @click="go(tab.path)"
    >
      <component :is="tab.icon" class="size-[19px]" />
      <span>{{ tab.label }}</span>
    </button>
  </nav>
</template>

<style scoped>
.mobile-tab-bar {
  position: fixed;
  inset: auto 0 0;
  z-index: 54;
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 2px;
  height: calc(60px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
  max-height: calc(60px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
  overflow: hidden;
  padding: 6px 8px calc(7px + var(--sai-bottom, env(safe-area-inset-bottom, 0px)));
  background: rgb(var(--s-surface-panel) / 0.88);
  border-top: 1px solid rgb(var(--s-on-surface) / 0.06);
  border-radius: 20px 20px 0 0;
  box-shadow: 0 -12px 32px rgb(0 0 0 / 0.22);
  backdrop-filter: blur(24px) saturate(1.5);
  -webkit-backdrop-filter: blur(24px) saturate(1.5);
}

.mobile-tab-item {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 3px;
  min-height: 46px;
  border: 0;
  border-radius: 14px;
  background: transparent;
  color: rgb(var(--s-on-surface) / 0.44);
  font-size: 10px;
  font-weight: 500;
  letter-spacing: 0.02em;
  line-height: 1;
  transition:
    color 0.2s ease,
    transform 0.16s ease;
}

.mobile-tab-item::before {
  content: "";
  position: absolute;
  top: 2px;
  left: 50%;
  width: 38px;
  height: 27px;
  transform: translateX(-50%) scale(0.86);
  border-radius: 10px;
  background: rgb(var(--s-primary) / 0.14);
  opacity: 0;
  transition:
    opacity 0.2s ease,
    transform 0.24s cubic-bezier(0.16, 1, 0.3, 1);
}

.mobile-tab-item > svg {
  position: relative;
  z-index: 1;
  width: 20px;
  height: 20px;
  transition: transform 0.24s cubic-bezier(0.16, 1, 0.3, 1);
}

.mobile-tab-item > span {
  position: relative;
  z-index: 1;
}

.mobile-tab-item.active {
  color: rgb(var(--s-primary));
}

.mobile-tab-item.active::before {
  opacity: 1;
  transform: translateX(-50%) scale(1);
}

.mobile-tab-item.active > svg {
  transform: translateY(-1px);
  stroke-width: 2.2;
}

.mobile-tab-item:active {
  transform: scale(0.94);
}
</style>
