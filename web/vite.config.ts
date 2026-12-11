import { resolve } from "node:path";
import { readFile, writeFile } from "node:fs/promises";
import { defineConfig, type Plugin } from "vite";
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
 * 可视化 UI 调节器保存接口
 *
 * 只在开发服务器生效：调节器把覆盖写到 src/platform/ui-layout-overrides.json，
 * 应用启动时由 ui-layout.ts 编译成按页面/断点分组的 CSS。
 */
function uiLayoutPlugin(): Plugin {
  const file = resolve(root, "src/platform/ui-layout-overrides.json");
  const allowedProps = new Set([
    "width",
    "height",
    "translate",
    "padding",
    "margin",
    "gap",
    "font-size",
    "border-radius",
  ]);
  const valuePattern = /^-?\d+(?:\.\d+)?px(?: -?\d+(?:\.\d+)?px)?$/;
  const customIdPattern = /^[a-z0-9-]{1,40}$/;
  const customKinds = new Set(["text", "button", "card"]);
  const customActions = new Set(["none", "home", "search", "library", "favorites", "history"]);

  const normalizeCustom = (value: unknown): Record<string, string> | null => {
    if (!value || typeof value !== "object") return null;
    const item = value as Record<string, unknown>;
    const id = String(item.id ?? "").trim();
    const kind = String(item.kind ?? "").trim();
    const text = String(item.text ?? "").trim();
    const action = String(item.action ?? "none").trim();
    if (!customIdPattern.test(id)) return null;
    if (!customKinds.has(kind)) return null;
    if (!text || text.length > 80) return null;
    return {
      id,
      kind,
      text,
      action: customActions.has(action) ? action : "none",
    };
  };

  const sendJson = (res: any, status: number, data: unknown): void => {
    res.statusCode = status;
    res.setHeader("Content-Type", "application/json; charset=utf-8");
    res.setHeader("Cache-Control", "no-store");
    res.end(JSON.stringify(data));
  };

  const readBody = async (req: any): Promise<string> => {
    const chunks: Buffer[] = [];
    let size = 0;
    for await (const chunk of req) {
      const buffer = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
      size += buffer.length;
      if (size > 2 * 1024 * 1024) throw new Error("request body too large");
      chunks.push(buffer);
    }
    return Buffer.concat(chunks).toString("utf8");
  };

  return {
    name: "splayer-ui-layout",
    configureServer(server) {
      server.middlewares.use(async (req, res, next) => {
        const pathname = (req.url ?? "").split("?")[0];
        if (pathname !== "/__ui-tuner/load" && pathname !== "/__ui-tuner/save") {
          next();
          return;
        }

        try {
          if (pathname === "/__ui-tuner/load" && req.method === "GET") {
            try {
              const raw = await readFile(file, "utf8");
              sendJson(res, 200, JSON.parse(raw));
            } catch {
              sendJson(res, 200, { version: 1, overrides: [] });
            }
            return;
          }

          if (pathname === "/__ui-tuner/save" && req.method === "POST") {
            const raw = await readBody(req);
            const parsed = JSON.parse(raw) as { overrides?: unknown };
            if (!Array.isArray(parsed.overrides)) {
              sendJson(res, 400, { error: "overrides must be an array" });
              return;
            }

            const overrides = parsed.overrides
              .filter((item): item is Record<string, any> => !!item && typeof item === "object")
              .slice(0, 2000)
              .map((item) => {
                const props: Record<string, string> = {};
                for (const [key, value] of Object.entries(item.props ?? {})) {
                  if (!allowedProps.has(key) || typeof value !== "string") continue;
                  const normalized = value.trim();
                  if (!valuePattern.test(normalized)) continue;
                  props[key] = normalized;
                }
                const custom = normalizeCustom(item.custom);
                const hidden = item.hidden === true;
                const selector = custom
                  ? `[data-ui-custom-id="${custom.id}"]`
                  : String(item.selector ?? "")
                      .trim()
                      .slice(0, 500);
                return {
                  page: String(item.page ?? "")
                    .trim()
                    .toLowerCase()
                    .slice(0, 48),
                  mode: item.mode === "tablet" ? "tablet" : "phone",
                  selector,
                  label:
                    typeof item.label === "string" ? item.label.trim().slice(0, 80) : undefined,
                  props,
                  hidden: hidden || undefined,
                  custom: custom ?? undefined,
                };
              })
              .filter(
                (item) =>
                  /^[a-z0-9-]{1,48}$/.test(item.page) &&
                  !!item.selector &&
                  !/[{};@<>]/.test(item.selector) &&
                  (Object.keys(item.props).length > 0 || item.hidden || !!item.custom),
              );

            const payload = {
              version: 1,
              updatedAt: new Date().toISOString(),
              overrides,
            };
            await writeFile(file, `${JSON.stringify(payload, null, 2)}\n`, "utf8");
            sendJson(res, 200, {
              ok: true,
              file: "src/platform/ui-layout-overrides.json",
              count: overrides.length,
            });
            return;
          }

          sendJson(res, 405, { error: "method not allowed" });
        } catch (error) {
          sendJson(res, 500, {
            error: error instanceof Error ? error.message : String(error),
          });
        }
      });
    },
  };
}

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
    watch: {
      ignored: ["**/target/**", "**/src/platform/ui-layout-overrides.json"],
    },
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
    uiLayoutPlugin(),
  ],
});
