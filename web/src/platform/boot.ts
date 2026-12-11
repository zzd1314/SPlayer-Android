/**
 * 渲染层启动入口
 * 先安装 Android 版 window.api，再执行上游 bootstrap 流程
 */
import { installAndroidApi } from "./android-api";
import { initPluginRuntime } from "./plugin-runtime";
import { installUiLayout } from "./ui-layout";
import "./android.css";
import "./mobile-theme.css";

// 真机由 WebView 注入 window.SPlayerAndroid；桌面浏览器预览时退回内存模拟桥
if (!window.SPlayerAndroid) {
  const { installMockBridge } = await import("./mock-bridge");
  installMockBridge();
}

installAndroidApi();

// 可视化调节器保存的页面/断点样式，在建应用前先注入
installUiLayout();

// 插件运行时在后台装载，避免拖慢首屏
void initPluginRuntime().catch((error) => console.warn("[plugin] 初始化失败", error));

void import("../bootstrap");
