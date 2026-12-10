import { resolve } from "node:path";
import { defineConfig } from "vite";
import UnoCSS from "unocss/vite";
import vue from "@vitejs/plugin-vue";
import AutoImport from "unplugin-auto-import/vite";
import Icons from "unplugin-icons/vite";
import IconsResolver from "unplugin-icons/resolver";
import { FileSystemIconLoader } from "unplugin-icons/loaders";
import RekaResolver from "reka-ui/resolver";
import Components from "unplugin-vue-components/vite";

const root = import.meta.dirname;

/**
 * 渲染层构建配置
 *
 * 与上游 electron.vite.config.ts 的 renderer 段保持一致，
 * 仅去掉 Electron 主进程 / 多窗口相关入口。
 */
export default defineConfig({
  root,
  base: "./",
  publicDir: resolve(root, "public"),
  define: {
    __APP_VERSION__: JSON.stringify("1.2.1"),
    __APP_REPO_URL__: JSON.stringify("https://github.com/SPlayer-Dev/SPlayer-Next"),
    __APP_REPO_NAME__: JSON.stringify("SPlayer-Next"),
    __APP_AUTHOR__: JSON.stringify("imsyy"),
    __APP_HOMEPAGE__: JSON.stringify("https://splayer-next.imsyy.top"),
    __APP_AUTHOR_URL__: JSON.stringify("https://imsyy.top"),
    __COMMIT_HASH__: JSON.stringify("android-port"),
    __COMMIT_DATE__: JSON.stringify("2026-12-09"),
  },
  resolve: {
    alias: {
      "@": resolve(root, "src"),
      "@shared": resolve(root, "shared"),
      "@windows": resolve(root, "windows"),
      "@root": root,
    },
  },
  server: {
    port: 5173,
    watch: { ignored: ["**/target/**"] },
  },
  build: {
    outDir: resolve(root, "dist"),
    emptyOutDir: true,
    target: "chrome100",
    chunkSizeWarningLimit: 4096,
  },
  plugins: [
    vue(),
    UnoCSS(),
    AutoImport({
      imports: ["vue", "pinia", "vue-router", "@vueuse/core", "vue-i18n"],
      dts: resolve(root, "auto-imports.d.ts"),
    }),
    Icons({
      compiler: "vue3",
      scale: 1,
      customCollections: {
        sp: FileSystemIconLoader("./src/assets/icons"),
      },
    }),
    Components({
      dirs: ["src/components"],
      dts: resolve(root, "components.d.ts"),
      resolvers: [RekaResolver(), IconsResolver({ prefix: "icon", customCollections: ["sp"] })],
    }),
  ],
});
