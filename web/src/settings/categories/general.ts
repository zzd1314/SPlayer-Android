import type { SettingCategory } from "@/types/settings-schema";
import { LOCALES } from "@shared/types/settings";
import StorageManager from "@/components/settings/custom/StorageManager.vue";
import IconLucideCog from "~icons/lucide/cog";

/** 桌面端专属设置项在 Android 容器中不展示 */
const isDesktop = (): boolean => window.api?.system?.platform !== "android";

const generalCategory: SettingCategory = {
  id: "general",
  icon: IconLucideCog,
  sections: [
    {
      id: "language",
      items: [
        {
          key: "language",
          type: "select",
          binding: { store: "settings", path: "locale" },
          options: LOCALES.map(({ value, label }) => ({ value, label })),
          defaultValue: "zh-CN",
        },
      ],
    },
    {
      id: "systemConfig",
      items: [
        {
          key: "rememberWindowState",
          type: "switch",
          binding: { store: "settings", path: "system.system.rememberWindowState" },
          defaultValue: true,
          visible: isDesktop,
        },
        {
          key: "borderlessWindow",
          type: "switch",
          binding: { store: "settings", path: "system.system.borderlessWindow" },
          defaultValue: true,
          visible: isDesktop,
          confirm: {
            titleKey: "settings.confirm.restartRequiredTitle",
            contentKey: "settings.confirm.restartRequiredContent",
            type: "warning",
            confirmTextKey: "common.saveAndRelaunch",
          },
          action: async () => {
            await window.api.system.relaunch();
          },
        },
        {
          key: "taskbarProgress",
          type: "switch",
          binding: { store: "settings", path: "system.system.taskbarProgress" },
          defaultValue: true,
          visible: isDesktop,
        },
        {
          key: "taskbarThumbnailCover",
          type: "switch",
          binding: { store: "settings", path: "system.system.taskbarThumbnailCover" },
          defaultValue: true,
          visible: () => isDesktop() && navigator.platform.startsWith("Win"),
        },
        {
          key: "orpheusProtocol",
          type: "switch",
          binding: { store: "settings", path: "system.system.registerOrpheusProtocol" },
          defaultValue: false,
          visible: isDesktop,
        },
        {
          key: "closeAction",
          type: "select",
          binding: { store: "settings", path: "appearance.closeAction" },
          options: [
            { value: "quit", labelKey: "settings.closeAction.quit" },
            { value: "hide", labelKey: "settings.closeAction.hide" },
          ],
          defaultValue: "hide",
          visible: isDesktop,
        },
        {
          key: "rememberCloseChoice",
          type: "switch",
          binding: { store: "settings", path: "appearance.rememberCloseChoice" },
          defaultValue: false,
          visible: isDesktop,
        },
      ],
    },
    {
      id: "debug",
      items: [
        {
          key: "showPerformanceMonitor",
          type: "switch",
          binding: { store: "settings", path: "appearance.showPerformanceMonitor" },
          defaultValue: false,
          visible: isDesktop,
        },
      ],
    },
    {
      id: "backupReset",
      items: [
        {
          key: "storageManager",
          type: "custom",
          component: StorageManager,
          fullWidth: true,
          keywords: [
            "settings.backup.label",
            "settings.restore.label",
            "settings.resetSettings.label",
            "settings.resetAll.label",
          ],
        },
      ],
    },
  ],
};

export default generalCategory;
