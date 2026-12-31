# WP2 分步实现计划与整体路线图

> **状态（2027-01-01）**：本计划中的 Step 2.0–2.4 与本地特性移植均已在 `wip/WP2` 实现（`8ad877e`…`b40de86`）；实现状态、单测/构建证据与已知限制见 [`WP2_STATUS.md`](WP2_STATUS.md)。真机冒烟 NOT RUN。
>
> 基于分支 `wip/wp1`（`3eb1477`）切出 `wip/WP2`。按“**每步先 Review、确认后再实现**”的方式推进。

---

## 一、产品定位与总体路线图

**核心定位**：不是重型的“手机里 AI 操作系统”（如 Operit），而是**极轻、隐私可控、跨品牌、能看能说、随时可插手纠偏的 AI 手机搭子**。

| 阶段 | 范围 | 说明 |
| :--- | :--- | :--- |
| **WP2**（当前） | 跨品牌特权底座（System / Root / Shizuku）+ 供应链清理与 WP1 修复 + 打断/接管/纠偏 + 屏幕理解与响应加速 | 不做纯无障碍执行后端（Google Play 2026-01 起禁用，且受限于 `FLAG_SECURE`/受限设置）；统一走 `PrivilegedWorker` |
| **WP3** | Live Chat 模式 | 原生 `AudioRecord` (AEC) + `AudioTrack` + 轻量 `LiveSessionBackend`（首发 `gemini-live-1`），支持边看屏边聊、语音派活与口头纠偏 |
| **WP4** | 后台虚拟屏模式（VirtualDisplay） | 基于 WP2 预留的 `displayId`，落地独立虚拟屏运行 App + 跨屏冲突处理 + 画中画实时预览与一键接管 |
| **WP5** | 轻量个性化记忆 | 复用本地 `ChatStore` SQLite + FTS5，沉淀用户画像与纠偏/操作习惯，提供透明可控的记忆管理页 |

---

## 二、WP2 分步拆解

| 小步 | 范围 | 核心产出 |
| :--- | :--- | :--- |
| **Step 2.0** | 官方源替换与 `0.21.0 / 2.5.0` 升级 + WP1 6 项 Review 修复 + `FrameChangeDetector` 4.2s → <1s 提速 | 去除 `DenisovAV/flutter_edge_ai` 个人源；修完安全与可靠性遗留项；砍掉动作后 4.2 秒无意义死等 |
| **Step 2.1** | `IPrivilegedWorker.aidl` 合约 + `PrivilegedWorkerCore` 抽取 | 预留 `int displayId`（为 WP4 虚拟屏留口子）、`SharedMemory` 截屏（绕开 Binder 1 MB 上限）、`dumpUiTree(int displayId)`；System 模式进程内直调零回归 |
| **Step 2.2** | Shizuku 精简 AIDL/Binder stub + Root `app_process` 通道 + Standalone 构建 | 保留 `moe.shizuku.api.BinderContainer`（兼容官方 Shizuku / Shizuku Next / Android 17 / Sui）；`RootWorkerMain` + `PrivilegedBridgeProvider`；`PrivilegedBackendManager`；`BUILD_MODE=standalone` 跨品牌无 `sharedUserId` 构建 |
| **Step 2.3** | 非系统签名悬浮窗兼容 + 随时打断 / 手动接管 / 文字纠偏续跑 | 运行时无 `INTERNAL_SYSTEM_WINDOW` 时自动降级 `TYPE_APPLICATION_OVERLAY`；升级 `ConfirmDialogView` 支持输入纠偏、手动接管、直接继续、停止；暴露统一 `resumeWithSteering(String)`（供 WP3 Live Chat 口头纠偏复用） |
| **Step 2.4** | 屏幕理解混合加速 | 基于 `PrivilegedWorker` 提取精简 UI 控件树（可点击/可编辑节点文本与坐标）+ 低清截图单跳直出，降低 Token 开销与坐标点击误差 |

---

## 三、Step 2.0 精确改动清单

### A. 供应链替换与 LiteRT-LM `0.21.0` / LiteRT `2.5.0` 升级

实测 Google 官方 Maven (`https://dl.google.com/android/maven2`)：
- `litertlm-android:0.21.0` 的 `liblitertlm_jni.so` 已拆分架构，`DT_NEEDED` 显式动态链接 `libLiteRt.so`，因此需配套拉取 `litert-ynnpack:2.5.0`（`libLiteRt.so`）与 `litert-gpu:2.5.0`（`libLiteRtClGlAccelerator.so`）。
- `litert-npu-runtime-qualcomm:2.5.0` AAR 同时包含 `libLiteRtDispatch_Qualcomm.so` 与 `libLiteRtCompilerPlugin_Qualcomm.so`，导出新版版本化 C ABI 符号 `LiteRtDispatchQueryInterface@@VERS_1.0` / `LiteRtCompilerPluginQueryInterface@@VERS_1.0`，与 `libLiteRt.so (2.5.0)` 精确匹配。
- 注意：LiteRT 2.5.0 对高通 QNN/QAIRT 驱动版本要求较高（实测社区使用 QAIRT 2.50+ / 2.52+；旧机型若驱动过旧会自动回退 GPU/CPU）。
- 工具链要求：`litertlm-android:0.21.0` 使用 **Java 25 字节码（class version 69）**，`WITH_LITERTLM=1` 构建需 **JDK 25+** 与 Android SDK **`build-tools >= 37.0.0`**（纯远端版仍兼容 JDK 17+/21+ 与 `build-tools >= 35`）。

涉及文件：
1. `tools/fetch-litertlm.sh`：升级 `litertlm-android` 至 `0.21.0`，新增 `litert-ynnpack:2.5.0`、`litert-gpu:2.5.0`（全量 SHA-256 校验），生成的 `libs/litertlm/Android.bp` 映射稳定模块名 `aiphone-litertlm-jni`、`aiphone-litert-core`、`aiphone-litert-gpu`。
2. `tools/fetch-npu-libs.sh`：移除 `DenisovAV/flutter_edge_ai`；改为从 Google 官方 Maven 下载 `litert-npu-runtime-qualcomm:2.5.0`（校验 AAR 与两个 `.so` 的 SHA-256），新增 `--dispatch-only` 供无真机环境验证下载与提取；保留 `adb pull` 本机 QNN 库的流程。
3. `tools/build-apk.sh`：`WITH_LITERTLM=1` 时将 `liblitertlm_jni.so`、`libLiteRt.so`、`libLiteRtClGlAccelerator.so` 三个 `.so` 均以未压缩（`zip -0`）打入 `lib/arm64-v8a/`。
4. `Android.bp`：`with_litertlm.jni_libs` 更新为上述 3 个核心模块；`with_npu.jni_libs` 保留 Dispatch 与 CompilerPlugin 模块。

### B. WP1 Review 6 项修复

5. `src/com/android/aiphoneassistant/AppCatalog.java`：新增 `isSafeUriScheme(String)` 拦截 `file`/`content`/`intent`/`javascript`/`data`/`tel`/`sms`/`smsto`/`mms`/`mmsto`/`voicemail`/`android-app`/`package`；在 `buildLaunchIntent()` 校验；`build()` 将 `GET_ACTIVITIES` 改为 `0`（`pi.activities` 未被使用，后续按需单包查询即可）。
6. `src/com/android/aiphoneassistant/AIPhoneAssistantService.java`：`handleDeviceAction()` 的 `OPEN_URI` 分支统一执行 `AppCatalog.isSafeUriScheme()` 校验。
7. `src/com/android/aiphoneassistant/LLMClientService.java`：新增 `extractDecisionJson(String)`（感知字符串与转义的括号配平扫描），优先取最后一个包含 `"action"` 或 `"steps"` 的合法顶层 JSON 对象，避免 Strong 思考文本前文示例干扰解析。
8. `src/com/android/aiphoneassistant/TextInputAccessibilityService.java`：`focusedEditable()` 仅在 `editable != root` 时回收 `root`；`ensureEnabled()` 按 `:` 拆分并用 `ComponentName.unflattenFromString()` 比较，防止短类名/全类名重复追加。
9. `src/com/android/aiphoneassistant/InputInjectionService.java`：修复 `swipe()`/`drag()` 中断时 `ACTION_UP` 坐标错位（改为实时步进坐标 `curX/curY`），`drag()` 350ms hold 阶段响应中断并返回 `false`；`doubleTap()` 在 120ms 间隔被中断后不补发第二次点击。
10. `src-litertlm/com/android/aiphoneassistant/LiteRtLmBackend.java`：`ensureEngine()` 缓存 key 在 NPU 模式下纳入 `npuDir`。
11. `src/com/android/aiphoneassistant/ScreenCaptureService.java`：`captureFrame()` 解包 `InvocationTargetException` 识别底层 `SecurityException`；修正注释（`ScreenCapture` 始于 Android 14 / API 34）。
12. `src/com/android/aiphoneassistant/SettingsActivity.java`：`Strong Backend` 行移入 `LocalInference.isAvailable()` 条件块内；`updateDisplay()` 补刷 `mProviderText`；`dumpAppCatalog()` 刷新前调用 `AppCatalog.invalidate()`。

### C. `FrameChangeDetector` 动作后响应提速（~4.2s → <1s）

现状：动作注入后固定等待 `POST_ACTION_COOLDOWN_MS = 1200ms`，再要求连续 `5` 帧 × `500ms` 轮询稳定（`2.5s`），每步白白发呆约 4.2 秒；局部小变化（如输入文字/勾选）还需等 20s 看门狗超时。

13. `src/com/android/aiphoneassistant/FrameChangeDetector.java`：
    - `STABLE_FRAMES_REQUIRED = 2`（原 `5`）
    - `MIN_ANALYSIS_INTERVAL_MS = 600`（原 `1500`）
    - `POST_ACTION_COOLDOWN_MS = 300`（原 `1200`）
    - 新增 `POST_ACTION_CHANGE_FLOOR = 0.6` 与 `POST_ACTION_FALLBACK_MS = 1800`，动作后画面已稳定且有微小变化（`>0.6%`）立即触发，或无变化稳定满 `1.8s` 后快速重分析；
    - 新增 `isAwaitingSettle()`，以及便于纯 JVM 单测的 package-private `shouldAnalyzeThumb(int[], long)` / `notifyActionInjectedAt(long)`。
14. `src/com/android/aiphoneassistant/AIPhoneAssistantService.java`：
    - `ACT_HIDE_DELAY_MS` 从 `400ms` 降至 `220ms`；
    - `mCaptureRunnable` 在 `mFrameDetector.isAwaitingSettle()` 为真时将轮询间隔临时收敛至 `<=150ms`，稳定后自动恢复配置间隔（默认 `500ms`）。

---

## 四、Step 2.0 验证标准

1. `rg -n "DenisovAV|flutter_edge_ai" .` 零命中。
2. `tools/fetch-npu-libs.sh --dispatch-only` 通过官方 AAR 与两个 `.so` 的 SHA-256 校验。
3. 远端版 `tools/build-apk.sh` 与端侧版 `WITH_LITERTLM=1 tools/build-apk.sh` 均构建通过，端侧 APK 内 `lib/arm64-v8a/` 包含未压缩存储的 `liblitertlm_jni.so`、`libLiteRt.so`、`libLiteRtClGlAccelerator.so`。
4. 纯 JVM 单测覆盖 `AppCatalog.isSafeUriScheme()`、`FrameChangeDetector` 冷却/稳定/微变化/兜底触发时序、以及 `LLMClientService.extractDecisionJson()` 嵌套与转义解析边界用例。
