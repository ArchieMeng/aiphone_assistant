# WP2 实现状态与验证记录

> 分支：`wip/WP2`（基于 `wip/wp1` / `3eb1477` 切出）
> 最新提交：`3035047`（abort-sync 真机 bug 修复）；源码基线 `b40de86`（Step 2.4）；文档/CI 更新见 `9104f94` 及后续提交；**未合并、未推送上游 PR**
> 计划原文见 [`WP2_PLAN.md`](WP2_PLAN.md)。
> 工作区证据日志（未随仓库提交）：开发工作区 `.dsh-logs/wp2-logs/`（`baseline.md`、`step21-evidence.md`、`step22-evidence.md`、`step23-evidence.md`、`step24-evidence.md`、`step2c-evidence.md`、`local-delta.md`）。

## 1. 总体状态

| 项目 | 状态 |
| :--- | :--- |
| Step 2.0（LiteRT-LM 0.21.0 / LiteRT 2.5.0 + WP1 Review 修复 + `FrameChangeDetector` 提速） | **已实现**（`8ad877e`，单测 `ebfd89c`） |
| Step 2.1（`IPrivilegedWorker` + `CaptureResult`/SharedMemory + `PrivilegedWorkerCore` + backend seam） | **已实现**（`590e310`） |
| Step 2.2（Shizuku 13.1.5 + Root `app_process` + `PrivilegedBackendManager`/Selector + standalone 构建） | **已实现**（`94274ee`） |
| Step 2.3（overlay 降级 + 打断/接管/纠偏续跑 + 通知 Continue + 设置悬浮窗权限行） | **已实现**（`7d6bb57`） |
| 本地特性移植（`ask_user`/`AskUserActivity`、任务确认/计划 + `task_hint`/Task Notes、打断条阶段图标） | **已实现**（`03c2a73`） |
| Step 2.4（UI 控件树 + 低清截图混合理解、节点索引点击、768px 截图、Settings 开关） | **已实现**（`b40de86`） |
| 纯 JVM 单测 | **96 / 96 PASS**（`tools/run-tests.sh`，在 `b40de86` 上复跑确认） |
| 4 个 APK 变体构建（system / standalone × remote / LiteRT-LM） | **4 / 4 PASS**（`tools/build-apk.sh`） |
| Soong 模块构建 + R8 收缩（本地 `caihong` 树，`03c2a73`） | **PASS**：`BUILD_RC=0`，APK 489,101 B，sha256 `d0ee26afdf64768319de869f9f83b5670827224b585af78133de0f7c8e8f9137`（`r8`/`align`/`signapk`/`dexpreopt` 全部成功） |
| Soong 构建覆盖 `b40de86`（Step 2.4） | **PASS**：`BUILD_RC=0`，APK 501,389 B，sha256 `8dd15d6b617382616ac71dac9ffc3960ac79acbdbb5c911114f5d90c2f681874`（增量构建；仅首次因 mtime 旧未重编资源，touch 后通过） |
| Soong `with_litertlm=true` 配置 / 完整 `bash build.sh` | **NOT RUN**（仅验证 remote-only 模块 + R8） |
| 真机冒烟（moto X40 / Android 17 / Shizuku 13.6.0 shell 模式） | **PASS（部分覆盖）**：standalone 安装/运行、Shizuku 后端、截屏、UI tree、节点点击、文本输入、open_app、expand_notifications、ask_user、打断/纠偏续跑/接管/继续/停止全部通过；发现并修复 abort 标志残留 bug（`3035047`）。Root 模式、LiteRT-LM 推理、System 模式仍未测（详见证据 `device-test-shizuku-20270101.md`） |
| 产品镜像包含（`PRODUCT_PACKAGES += AIPhoneAssistant privapp-permissions-aiphoneassistant`） | **未配置**：模块可构建并安装到 `out/.../system_ext/priv-app/`，但本地 `caihong` `device.mk` 尚未列出，需单独补 device 集成 |

> **结论**：WP2 代码、96 项单测、4 个 APK 变体构建、`b40de86` 上的 Soong/R8 树内构建均已通过；moto X40（Android 17）上的 Shizuku standalone 真机冒烟（截屏/注入/UI tree/节点点击/文本/ask_user/打断/纠偏/接管/面板）已通过并修复 1 个真机 bug（`3035047`）。**Root 模式、LiteRT-LM 推理、System 模式仍未经真机验证**，`with_litertlm=true` 树内配置与 `device.mk` 的 `PRODUCT_PACKAGES` 仍需补齐。

## 2. 分步状态表

| 步骤 | 提交 | 主要内容 | 单测 | 构建 | 真机 |
| :--- | :--- | :--- | :---: | :---: | :---: |
| Step 2.0 | `8ad877e` impl + `ebfd89c` tests | LiteRT-LM `0.21.0` / LiteRT `2.5.0`（`litert-ynnpack` + `litert-gpu`，官方 Maven 替换个人源）；WP1 Review 6 项修复；`FrameChangeDetector` 动作后响应 ~4.2s → <1s；纯 JVM 测试框架 `tests/` + `tools/run-tests.sh` | 39 PASS | PASS（remote 132,953 B；LiteRT-LM 25,184,398 B） | NOT RUN |
| Step 2.1 | `590e310` | `IPrivilegedWorker.aidl`（含预留 `displayId`、`dumpUiTree`、`expandNotifications`/`expandQuickSettings`、`shutdown`/`destroy`）；`CaptureResult`（`SharedMemory`，绕开 Binder 1 MB 限制）；抽取 `PrivilegedWorkerCore`；`PrivilegedBackend`/`LocalPrivilegedBackend`/`PrivilegedBackendManager` seam；`UiTreeJson` + `TextInputAccessibilityService.dumpUiTree()` | 51 PASS | PASS（remote 141,145 B；LiteRT-LM 25,200,782 B） | NOT RUN |
| Step 2.2 | `94274ee` | Shizuku 13.1.5 固定/校验（`tools/fetch-shizuku.sh`，`ShizukuProvider`/`ShizukuBackend`/`PrivilegedWorkerService`，保留 `moe.shizuku.api.BinderContainer`）；Root（`RootBackend`、`RootWorkerMain`、`PrivilegedBridgeProvider` token 握手）；`PrivilegedBackendSelector`/Manager 自动选择与回退；standalone 构建（`BUILD_MODE=standalone`，剥离 `sharedUserId`） | 57 PASS | PASS（4 变体：system 182,105 B；standalone 182,105 B；LiteRT-LM 25,233,550 B ×2） | NOT RUN |
| Step 2.3 | `7d6bb57` | 非系统签名 overlay 降级（`TYPE_APPLICATION_OVERLAY`，`OverlayPolicy`）；`ConfirmDialogView` 输入纠偏/继续/接管/停止（含 IME/滚动/insets）；`resumeWithSteering(String)`、`ACTION_STEER`/`ACTION_RESUME`、`requestSteering`/`requestResume`；`SteeringPolicy`；通知 Continue 动作；Settings 悬浮窗权限行 | 67 PASS | PASS（4 变体：system 190,297 B；standalone 190,297 B；LiteRT-LM 25,249,934 B ×2） | NOT RUN |
| 本地特性移植 | `03c2a73` | `ask_user` + `AskUserActivity`（广播回传、180s 超时、每任务最多 3 次、暂停/停止取消）；任务确认/猜测计划弹窗 + 持久 `task_hint`（Task Notes）；`InterruptBarView` 阶段图标（observing/thinking/acting）；`ACTION_SCHEMA` 补齐 `ask_user`/`question` | 75 PASS | PASS（4 变体：system 202,585 B；standalone 202,585 B；LiteRT-LM 25,249,934 B ×2） | NOT RUN |
| Step 2.4 | `b40de86` | `UiTreePrompt`（纯 Java：节点过滤/优先级/60 节点上限/文本截断/节点中心解析）；`LLMClientService` 可选 UI tree 提示词、`node` 动作与解析、768px 截图、轮次日志；`AIPhoneAssistantService.dumpUiTreeForRound()`；Settings `Use UI tree` 开关（`KEY_USE_UI_TREE`，默认开）；`ask_user` 保留兼容 | 96 PASS | PASS（4 变体：system 210,777 B；standalone 210,777 B；LiteRT-LM 25,266,318 B ×2）；Soong PASS（b40de86，501,389 B） | NOT RUN |

## 3. 测试与构建证据摘要

### 3.1 纯 JVM 单测

```bash
BUILD_TOOLS=/path/to/build-tools/37.0.0 tools/run-tests.sh
```

- 在 `b40de86` 上复跑：`Tests: 96, passed: 96, failed: 0`。
- 覆盖：`AppCatalog.isSafeUriScheme`、`FrameChangeDetector` 冷却/稳定/微变化/兜底时序、`extractDecisionJson`、`parseIntentResponse`、`ACTION_SCHEMA`、`UiTreeJson`、`UiTreePrompt`、`OverlayPolicy`、`SteeringPolicy`、`PrivilegedBackendSelector`、本地特性解析、`LLMClientService` UI tree 提示词/图片尺寸矩阵。
- 历史测试数量：39（Step 2.0）→ 51（2.1）→ 57（2.2）→ 67（2.3）→ 75（本地移植）→ 96（2.4）。
- 日志：`step24-test.log`（最终 96）、`step2c-test.log`、`step23-test.log`、`step22-test.log`。

### 3.2 APK 构建（`b40de86` 最终产物）

环境：`BUILD_TOOLS=/home/kodi/OpensourceProjects/lineage/out/host/linux-x86/bin`（平台 SDK 37 工具）；remote 用 JDK 21，LiteRT-LM 用 JDK 25。变体顺序：先构建并重命名 LiteRT-LM 变体，最后构建 remote 变体，避免互相覆盖。

| 变体 | 命令（关键环境） | 输出 | 大小（bytes） | SHA-256 |
| :--- | :--- | :--- | ---: | :--- |
| System remote | `tools/build-apk.sh`（JDK 21） | `out/AIPhoneAssistant.apk` | 210,777 | `4e226a96d7f863f69ceb0b204d963bdbd8da3d2ae8ea28a07744b1da01659778` |
| Standalone remote | `BUILD_MODE=standalone tools/build-apk.sh`（JDK 21） | `out/AIPhoneAssistant-standalone.apk` | 210,777 | `898e4e64bb5e46d0a9c0f1a1bbdf2b0c02024264c780e5a214771c9d2e42e867` |
| System LiteRT-LM | `WITH_LITERTLM=1 tools/build-apk.sh`（JDK 25，随后重命名） | `out/AIPhoneAssistant-litertlm.apk` | 25,266,318 | `58e265519cd299d5cfe37897cc5b402caca8d8fbe59e979f8ac5df4808ec05df` |
| Standalone LiteRT-LM | `BUILD_MODE=standalone WITH_LITERTLM=1 tools/build-apk.sh`（JDK 25，随后重命名） | `out/AIPhoneAssistant-standalone-litertlm.apk` | 25,266,318 | `c056cae157e437bf570e2eb826d478924885c7eb3a36863543da06abaa89dcfc` |

- 上述 4 个 `.sha256` 旁车文件均已通过 `sha256sum -c` 校验（当前 `out/` 产物与 `b40de86` 一致）。
- 签名：AOSP 测试平台密钥，证书 SHA-256 `c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8`。
- LiteRT-LM APK 含未压缩、16 KB 对齐的 `lib/arm64-v8a/{liblitertlm_jni,libLiteRt,libLiteRtClGlAccelerator}.so`；remote APK 无 native lib。
- APK 字节不可复现（zip/apksigner 时间戳）；请以各 `.sha256` 文件为准，而非跨构建比较哈希。
- 各步骤历史哈希见 `step21-evidence.md`、`step22-evidence.md`、`step23-evidence.md`、`step2c-evidence.md`、`step24-evidence.md` §4。
- **未执行（针对 `b40de86`）**：`bash build.sh` 完整镜像、`with_litertlm=true` 的树内配置与真机安装/运行；树内 `m AIPhoneAssistant` 已在 `b40de86` 重跑通过（见 §3.3）。

### 3.3 Soong / R8 树内构建（本地 caihong 树）

- 范围：树内 `m AIPhoneAssistant`（caihong，Android 17 / SDK 37）；本地 `packages/apps/AIPhoneAssistant` 已同步到 `b40de86`（`03c2a73` 快照 + Step 2.4 增量；排除 `.github`/`demo_screens`/`libs/litertlm`，保留 `libs/shizuku`）。
- **b40de86（最终）**：日志 `.dsh-logs/build-srv-20270101-0217.log`；**`BUILD_RC=0`**（2027-01-01 02:20 +08:00，约 2 分钟增量）；`aapt2` → `javac` → `r8` → `align` → `signapk` → `Install` → `dexpreopt` 全部成功。产物 `out/target/product/caihong/system_ext/priv-app/AIPhoneAssistant/AIPhoneAssistant.apk`，**501,389 B**，sha256 `8dd15d6b617382616ac71dac9ffc3960ac79acbdbb5c911114f5d90c2f681874`；`UiTreePrompt` 及全部 WP2 类、4 条 `settings_use_ui_tree*` 字符串均在 APK 中。
- `03c2a73`（基线）：日志 `.dsh-logs/build-srv-20270101-0204.log`；`BUILD_RC=0`，APK **489,101 B**，sha256 `d0ee26afdf64768319de869f9f83b5670827224b585af78133de0f7c8e8f9137`；验证了 `Android.bp` 的 AIDL/Shizuku `static_libs` 与 `proguard.flags` keep 规则。
- 说明：`javac` 仅有 `androidx.annotation` 缺省枚举警告，R8 有 API 37 的 warning，均不阻塞；R8 收缩、签名与 dexpreopt 均实际执行。
- 增量构建注意：从 `git archive` 复制文件会保留旧 mtime，可能让 ninja 跳过 aapt2 资源重编（首次 `02:12` 构建即因此失败）；同步后需 `touch` 变更文件。
- 覆盖限制：`with_litertlm=true` 的 Soong 配置与完整 `bash build.sh`/镜像未跑；`WITH_LITERTLM=1` 仅通过 `tools/build-apk.sh` 验证。
- **镜像包含**：该构建只证明模块可构建并安装到 `out/.../system_ext/priv-app/`；`device/oneplus/caihong/device.mk` 尚未加入 `PRODUCT_PACKAGES += AIPhoneAssistant privapp-permissions-aiphoneassistant`，因此不会自动进入完整产品镜像，需 device 侧另行补充。

### 3.4 CI

`.github/workflows/build.yml` 已按 WP2 更新：JDK 25、build-tools `37.0.0`、运行 `tools/run-tests.sh`、缓存键纳入 `tools/fetch-shizuku.sh`/`tools/run-tests.sh`、构建并上传 4 个变体 + `.sha256` + 集成包，并在 `v*` tag 上发布。

### 3.5 真机验证（moto X40 / Android 17 / Shizuku 13.6.0）

2027-01-01 使用 standalone APK（remote，`versionName=15-standalone`）在 moto X40（`rtwo`，Android 17 / SDK 37，userdebug）上通过 Shizuku shell 模式（user service `com.android.aiphoneassistant:worker`）完成功能测试，mock OpenAI 服务经 `adb reverse` 接入。完整证据见工作区 `.dsh-logs/wp2-logs/device-test-shizuku-20270101.md` 与 `.dsh-logs/wp2-device-tests/shizuku/`。

| 项目 | 结果 |
|---|---|
| Shizuku 后端连接/授权 | PASS（Settings 显示 `Shizuku (ready)`） |
| 截屏（Shizuku worker） | PASS（首次瞬态失败后重试成功；非首次正常） |
| UI 控件树 + 节点索引点击 | PASS（`tap node 13 -> (1005,192)` 打开 Settings；`node 26 -> (540,1442)` 打开任务对话框） |
| 文本输入 | PASS（`ACTION_SET_TEXT` 将 EditText 设为 `hello world`，下一轮 UI tree 确认） |
| open_app / expand_notifications / key_press | PASS（worker 内 `StatusBarManager` 展开通知栏；BACK 关闭对话框） |
| ask_user | PASS（`AskUserActivity` 弹出、输入 `HomeWiFi`、下一轮 prompt 含答案） |
| 打断/纠偏续跑/接管/继续/停止 | PASS（`TYPE_APPLICATION_OVERLAY` 降级打断条、三击对话框、`Resumed from pause with steering: go back home`、`Manual takeover`、`Resumed from pause`、Stop task） |
| 发现并修复的 bug | **`3035047`**：守护型 Shizuku worker 残留上轮 `mAborted=true`，新任务首次点击返回 false（`Action aborted by interrupt`）；连接时 `syncAbortState` 修复，重装后复测 PASS |
| 未验证 | Root 模式（设备无 su）、LiteRT-LM 推理、真实云端 LLM、System/priv-app 模式回归 |

## 4. 已知限制与风险

1. **真机验证范围**：已在 moto X40（Android 17，Shizuku 13.6.0 shell 模式）验证 standalone 安装与运行、Shizuku 后端、截屏、UI tree、节点点击、文本输入（ACTION_SET_TEXT）、open_app、expand_notifications、ask_user、打断/纠偏续跑/接管/继续/停止；并修复守护型 worker 残留 abort 标志的 bug（`3035047`）。**未验证**：System/priv-app 回归、Root 模式（该机无 su）、LiteRT-LM 本地推理、真实云端 LLM、Shizuku root 启动、Sui、老 Android、通知 Continue 的实际点击（接管/继续通过打断条与对话框验证）。
2. **Soong/R8 覆盖范围有限**：`b40de86` 已在本地 `caihong` 树通过 `m AIPhoneAssistant`（`BUILD_RC=0`，含 R8 收缩、签名与 dexpreopt）；但 `with_litertlm=true` 的 Soong 配置与完整 `bash build.sh` 尚未在树内重跑。此外模块构建不等于镜像包含：本地 `caihong` `device.mk` 尚未加入 `PRODUCT_PACKAGES += AIPhoneAssistant privapp-permissions-aiphoneassistant`，需 device 侧补充后完整镜像才会带上该应用。
3. **Shizuku 运行时**：moto X40 上已验证 shizuku_server（shell 启动）+ 权限授权 + user service 连接与跨任务复用；发现首次 capture 偶发 `ApplicationSharedMemory not initialized`（约 0.5s 后重试成功），Shizuku 下 mirror fallback 因 `packageName must match the owner uid` 不可用（主路径可用）；`wait` 动作执行期间打断条不可触摸导致三击困难（建议保留可触摸）；无障碍服务在弹窗切换时偶发短暂重连（一轮退回纯截图后恢复）。其他 ROM/Sui/root 启动行为仍需验证。
4. **Root 运行时未验证**：`su` 路径发现（Lineage userdebug / Magisk / KernelSU 布局差异）、`ContentResolver.call` 到 `PrivilegedBridgeProvider` 的握手、hidden-API 豁免在 `app_process` 中的行为均需真机确认；失败时 `Auto` 模式下按选择器规则回退。
5. **Overlay / IME**：moto X40 上已验证 `TYPE_APPLICATION_OVERLAY` 降级打断条与对话框（`Confirm dialog shown (mode=app_overlay)`）、纠偏输入框（AOSP LatinIME）、`Steer & resume`/`Keep going`/`Take over`/`Stop task` 与三击重开对话框；IME resize/insets 在键盘弹出时正常（对话框上移）。通知 Continue 的实际点击、刘海/横屏、焦点归还（任务结束后回 ChatActivity）仍需更多设备验证；Android 13+ 未授予 `POST_NOTIFICATIONS` 时通知 Continue 可能不可见。
6. **UI tree 依赖无障碍服务**：Shizuku/Root worker 进程无无障碍连接，若未启用应用内无障碍服务，`dumpUiTree` 返回空树，自动降级回纯截图路径；提示词最多 60 个节点，`node` 仅支持 tap 类动作，越界/无效索引回退 `x`/`y` 或忽略。
7. **`ask_user` / 任务确认**：moto X40 上 `AskUserActivity` 后台拉起、输入答案并回传 observation 已验证通过；任务确认（intent check 返回 `needs_confirmation=false` 直接开始）已验证；需确认弹窗/计划与 `requestPlan` 分支、以及部分 ROM 的 BAL 拦截策略仍需验证。
8. **LiteRT-LM 0.21.0 / NPU**：LiteRT-LM 远端路径已构建验证；NPU 仅固定/校验了官方 `litert-npu-runtime-qualcomm:2.5.0` 下载（`--dispatch-only`），真机 QNN/QAIRT 驱动版本与 NPU 推理未验证；旧驱动会自动回退 GPU/CPU。
9. **构建/环境注意**：LiteRT-LM 需 JDK 25 + build-tools ≥ 37（Java 25 字节码）；remote-only 可 JDK 21+；`d8`/`apksigner` 依赖 `PATH` 上的 `java`；首次构建/测试需联网下载固定输入（缓存于 `.cache/`，`libs/` gitignored）。
10. **本地树同步 / 产品集成**：`packages/apps/AIPhoneAssistant` 已同步到 `b40de86` 并完成增量树内模块构建；`device/oneplus/caihong/device.mk` 的 `PRODUCT_PACKAGES += AIPhoneAssistant privapp-permissions-aiphoneassistant` 尚未加入，需 device 侧另行补充。

## 5. 如何构建与测试

```bash
# 0) 准备工具（示例；CI 用 JDK 25 + build-tools 37.0.0）
export JDK21=/usr/lib/jvm/java-21-openjdk
export JDK25=/usr/lib/jvm/java-25-openjdk
export BUILD_TOOLS=/path/to/android-sdk/build-tools/37.0.0   # 或 AOSP out/host/linux-x86/bin

# 1) 纯 JVM 单测（96 tests）
tools/run-tests.sh

# 2) remote-only（JDK 21+ / build-tools >= 35 即可；这里用 JDK 21）
PATH=$JDK21/bin:$PATH JAVAC=$JDK21/bin/javac BUILD_TOOLS=$BUILD_TOOLS tools/build-apk.sh
PATH=$JDK21/bin:$PATH JAVAC=$JDK21/bin/javac BUILD_TOOLS=$BUILD_TOOLS BUILD_MODE=standalone tools/build-apk.sh

# 3) LiteRT-LM（需 JDK 25+ / build-tools >= 37）
#    注意：脚本固定写出 out/AIPhoneAssistant*.apk；如需保留 4 个变体，请先构建
#    LiteRT-LM 变体并重命名（CI workflow 已这样做）。
PATH=$JDK25/bin:$PATH JAVAC=$JDK25/bin/javac BUILD_TOOLS=$BUILD_TOOLS WITH_LITERTLM=1 tools/build-apk.sh
PATH=$JDK25/bin:$PATH JAVAC=$JDK25/bin/javac BUILD_TOOLS=$BUILD_TOOLS WITH_LITERTLM=1 BUILD_MODE=standalone tools/build-apk.sh

# 4) 树内构建（b40de86 已验证模块构建+R8；LiteRT-LM 需产品 makefile 打开 with_litertlm 配置）
#    bash build.sh "$TREE" <lunch-combo>
```

## 6. 合并前检查清单

- [x] 真机冒烟（Shizuku shell，moto X40 Android 17）：standalone 安装、授权、截屏、UI tree、节点点击、文本输入、open_app、expand_notifications、ask_user、打断/纠偏/接管/继续/停止、overlay 降级（见 §3.5）。
- [ ] 真机冒烟（剩余）：System 回归；Shizuku（Sui、root 启动、拒绝/重连）；Root（userdebug su / Magisk / KernelSU、授权超时/拒绝、app 退出清理）；LiteRT-LM 推理；真实云端 LLM；通知 Continue 点击；刘海/横屏。
- [ ] Soong/R8：`b40de86` 已通过（`BUILD_RC=0`；含 `Android.bp`、`libs/shizuku/Android.bp`、`proguard.flags`）；仍需验证 `with_litertlm` Soong config 与 `WITH_LITERTLM=1` 树内构建。
- [ ] 产品集成：`device/oneplus/caihong/device.mk` 加入 `PRODUCT_PACKAGES += AIPhoneAssistant privapp-permissions-aiphoneassistant`，确认完整镜像包含应用与权限 XML。
- [ ] UI tree：真机确认 `UI tree dump`、`node` 点击落点与关闭开关后的行为。
- [x] 本地树同步到 `b40de86`（完成）；docs/README 一致性复核由本文件与 README 更新覆盖。
