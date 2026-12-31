# AI Phone Assistant - System Application

A resident AI phone agent, not a sideload: a privileged, platform-signed
system app for LineageOS/AOSP that watches the screen, asks a vision-capable
LLM what to do next, and injects touch/key input. Because it ships inside the
system image it needs no accessibility service and no root hacks for its core
loop. The same code base also builds a **standalone** (normal-app) variant for
other ROMs, which performs privileged capture/input through **Shizuku** or
**Root** (see [Privileged backends](#privileged-backends-system--shizuku--root)).

> **Status: alpha.** The WP1 feature set was built and tested on one device
> only — POCO F2 Pro (`lmi`) running LineageOS 22.2 / Android 15.
>
> **WP2 status:** Steps 2.0–2.4 and the local feature port are implemented on
> `wip/WP2` and verified by **96 pure-JVM tests**, four APK builds via
> `tools/build-apk.sh` (system / standalone × remote / LiteRT-LM), and a
> **Soong module + R8 build** on the local `caihong` tree at commit `03c2a73`
> (BUILD_RC=0). **On-device smoke testing of WP2 is NOT RUN** (no adb device was
> attached). Details, commits, build hashes and known limitations are tracked in
> [`docs/WP2_STATUS.md`](docs/WP2_STATUS.md).

Part of the [AgentVis-OS](https://github.com/AgentVis-OS) project:

| Repo | Role |
|------|------|
| **aiphone_assistant** (this repo) | the app: capture → LLM → input loop, chat UI, settings |
| [WD40](https://github.com/AgentVis-OS/WD40) | system integration: SELinux policy, `device.mk`, priv-app packaging |

This is an add-on for LineageOS, not a standalone OS.

**It is task-driven and off by default.** The assistant only runs when you
enable it in Settings *and* set a task; otherwise nothing is captured and no
network call is made.

## How it works

```
┌──────────────────────────────────────────────────────────────────┐
│                     AIPhoneAssistantService                       │
│                                                                  │
│  capture loop (background thread, every N ms)                    │
│      │                                                           │
│      ▼                                                           │
│  PrivilegedBackendManager ──► System (in-process)                │
│      │                        Shizuku (user service over binder) │
│      │                        Root (app_process + bridge)        │
│      ▼                                                           │
│  PrivilegedWorkerCore ──► captureDisplay / injectInput /         │
│      │                    dumpUiTree (± mirror VirtualDisplay)   │
│      ▼                                                           │
│  FrameChangeDetector ── only escalate on settled,                │
│      │                    meaningful screen changes              │
│      ▼                                                           │
│  LLMClientService ──► OpenAI-compatible vision API               │
│      │                 (low-res screenshot + optional UI tree    │
│      │                  + task + notes)                          │
│      ▼                                                           │
│  InputAction ──► backend.executeAction() (tap/swipe/…/text)      │
│                                                                  │
│  OverlayController: interrupt bar, pause/steering dialog,        │
│                     "thinking"/"acting" effect overlay           │
└──────────────────────────────────────────────────────────────────┘
```

- **Privileged backend**: capture, input injection and UI-tree dumps go through
  one `PrivilegedBackend` seam backed by `IPrivilegedWorker` AIDL. In system
  builds the default is an in-process direct call (`PrivilegedWorkerCore`) with
  zero Binder overhead; standalone builds use Shizuku or Root. See
  [Privileged backends](#privileged-backends-system--shizuku--root).
- **Capture**: uses the platform capture API (`IWindowManager.captureDisplay`,
  requires `READ_FRAME_BUFFER`), with a mirror `VirtualDisplay` +
  `ImageReader` fallback (requires `CAPTURE_VIDEO_OUTPUT`). Works on Android
  13–15; the old `SurfaceControl.screenshot()` reflection path was removed
  from the framework in Android 12 and never worked here. Over the Binder
  transports, screenshots travel as a `CaptureResult` wrapping
  `android.os.SharedMemory` (an fd, not a 1 MB Binder copy).
- **Gating**: a frame is only sent to the LLM when the screen settled after a
  transition and changed meaningfully vs. the last analyzed frame, with rate
  limiting and a post-action cooldown to avoid feedback loops. WP2 also cut the
  post-action settle wait: after an action the first meaningful change is
  analysed immediately, with a short fallback timer when the screen does not
  change.
- **Actions**: `tap`, `swipe`, `long_press`, `double_tap`, `drag`, `scroll`,
  `key_press`, `text_input`, `open_app`, `open_shortcut`, `open_uri`,
  `list_apps`, `expand_notifications`, `expand_quick_settings`, `wait`,
  `ask_user`, `none`. The model sees a downscaled screenshot (and optionally a
  UI tree); returned coordinates are rescaled to real screen pixels before
  injection.
- **Task**: configured in Settings or from the chat screen. Included in every
  prompt; the model is explicitly allowed (and asked) to answer `none` when no
  action helps or the task is done.
- **Interrupt / takeover**: a triple-tap on the top bar pauses the loop and
  opens a steering dialog; after a manual takeover the user can resume from the
  interrupt bar or the foreground notification. See
  [Interrupt, takeover and steering](#interrupt-takeover-and-steering).

## Privileged backends: System / Shizuku / Root

WP2 decouples the app from system privileges. `PrivilegedBackendManager`
auto-selects the first available transport in this order:

| Backend | How it runs | Requirement |
|---|---|---|
| **System** | `PrivilegedWorkerCore` called in-process (`LocalPrivilegedBackend`) | platform-signed priv-app in the system image (`BUILD_MODE=system`) |
| **Shizuku** | `PrivilegedWorkerService` (`IPrivilegedWorker.Stub`) loaded as a Shizuku user service; the binder is obtained through `moe.shizuku.api.BinderContainer` | Shizuku / Sui / compatible fork installed and the app authorized |
| **Root** | `su` starts an `app_process` worker (`RootWorkerMain`), which registers its binder through `PrivilegedBridgeProvider` with a per-launch random token | working `su` (userdebug Lineage `su`, Magisk, KernelSU) |

- **Selection** lives in `PrivilegedBackendSelector`: in `Auto` mode System wins,
  then Shizuku, then Root, then Unavailable. Explicit modes (`System`, `Shizuku`,
  `Root`) are strict; only `Auto` falls back from an unavailable/denied Shizuku
  to Root.
- **Settings → Privileged Backend** shows the active backend and its status.
  **Refresh / Authorize Backend** re-detects and, for Shizuku, asks for
  permission; it is refused while a task is running. **Privileged Backend Mode**
  offers `Auto (System → Shizuku → Root)`, `System (in-process)`, `Shizuku` and
  `Root (su)`.
- **Shared contract**: `IPrivilegedWorker.aidl` + `CaptureResult` exposes
  `captureDisplay(displayId)`, display metrics, tap/swipe/drag/long_press/
  double_tap/key/text/scroll input, abort, `dumpUiTree(displayId)`,
  `expandNotifications`/`expandQuickSettings`, `shutdown` and Shizuku's reserved
  `destroy()`. Every call takes a `displayId`; non-default display capture is
  reserved for the WP4 virtual-screen work.
- **Shizuku jar pinning**: `tools/fetch-shizuku.sh` downloads and
  SHA-256-verifies the Shizuku 13.1.5 API/provider AARs (plus the `aidl`/`shared`
  transitive artifacts) into `libs/shizuku/` (gitignored) and generates
  `libs/shizuku/Android.bp` for Soong. The first build needs network; later
  builds use `.cache/shizuku`.
- **Root worker lifecycle**: `RootBackend` detects `su` without prompting, and
  only launches the worker when a task starts or the user taps Refresh. The
  worker exits when the app binder dies or `shutdown()` is called, so no orphan
  root process is left behind.

**Not yet verified on hardware:** the Shizuku/Sui runtime, the Root
`app_process` worker and its provider handshake, and System-mode regression
after the refactor were only build- and unit-tested in WP2. See
[Known limitations](#known-limitations).

## System and standalone builds

`tools/build-apk.sh` can produce two flavours of the same package:

| Mode | Command | Output | Manifest |
|---|---|---|---|
| **system** (default) | `tools/build-apk.sh` | `out/AIPhoneAssistant.apk` | keeps `android:sharedUserId="android.uid.system"` |
| **standalone** | `BUILD_MODE=standalone tools/build-apk.sh` | `out/AIPhoneAssistant-standalone.apk` | strips `sharedUserId`; installs as a normal app |

- Both variants keep the same package name, providers/authorities and signing
  key (the public AOSP test platform key); standalone appends `-standalone` to
  `VERSION_NAME`.
- **Standalone** is for ROMs where you cannot (or do not want to) integrate a
  priv-app. It has no system uid and none of the signature permissions are
  granted; it must use **Shizuku or Root** for capture and input.
- **Standalone needs "Display over other apps" (`SYSTEM_ALERT_WINDOW`)** so the
  interrupt bar and the pause/steering dialog (`TYPE_APPLICATION_OVERLAY`) can
  appear. Settings → **Overlay Windows** shows the state and offers **Grant
  Overlay Permission**. Without it, the task still runs, but the bar/dialog
  cannot be shown: the service logs, shows a throttled toast and adds the
  overlay hint to the foreground notification (which carries **Continue** if
  the task is already paused or taken over).
- **Accessibility** is optional for the core loop but required for the
  accessibility text-input path and for the Step 2.4 **UI tree** in Shizuku/Root
  mode (a Shizuku user service or root `app_process` has no accessibility
  connection, so the app process's `TextInputAccessibilityService` supplies the
  tree). Without it, the UI tree silently degrades to screenshot-only.
- The standalone APK still *declares* the signature permissions
  (`READ_FRAME_BUFFER`, `INJECT_EVENTS`, `CAPTURE_*`, `INTERNAL_SYSTEM_WINDOW`,
  `WRITE_SECURE_SETTINGS`); they are simply not granted to a normal app.

## Interrupt, takeover and steering

- **Interrupt bar**: shown at the top while a task runs; triple-tap it to pause.
  In system builds it prefers the status-bar overlay type and falls back to
  `TYPE_APPLICATION_OVERLAY`; in standalone builds it uses
  `TYPE_APPLICATION_OVERLAY` (see `OverlayPolicy`). Its phase glyph shows
  observing / thinking / acting.
- **Pause / steering dialog** (`ConfirmDialogView`, brought up by the triple-tap
  and also re-openable from the interrupt bar after a takeover):
  - **Keep going** — resume without changes.
  - **Steer & resume** — type free-form steering/extra instructions; they are
    appended to the prompt as a user observation and the next round is forced.
  - **Take over** — keep the assistant paused; manually finish what you want,
    then press **Continue** on the notification or triple-tap the restored bar.
  - **Stop task** — abort the running task.
  The dialog is focusable and IME-aware (`TYPE_APPLICATION_OVERLAY`, scrollable
  card, insets padding).
- **Programmatic entry points** for future WP3 live chat: `ACTION_STEER` /
  `EXTRA_STEERING`, `ACTION_RESUME`, `requestSteering(Context, String)`,
  `requestResume(Context)` and `public boolean resumeWithSteering(String)` on
  `AIPhoneAssistantService`. If steering arrives while a round is in flight, the
  stale LLM round is cancelled so the next prompt includes the steering text.
- **Overlay permission missing**: `OverlayController` reports unavailable
  instead of crashing; Settings shows the overlay status, the service shows a
  throttled toast and adds a hint to the notification, and an already
  paused/taken-over task can still be resumed through the notification
  **Continue** action.
- **Not yet device-verified**: IME behavior in a focusable overlay window,
  fallback-bar placement under cutouts/landscape, focus return after dialog
  dismiss, and the notification Continue action.

## Screen understanding: UI tree + low-res screenshot

WP2 Step 2.4 adds a hybrid path for **remote** models (and works with the
on-device backend too):

- **Settings → Use UI tree (screen understanding)** (default **on**,
  `KEY_USE_UI_TREE`). When enabled, once per analysis round the service calls
  `dumpUiTree(Display.DEFAULT_DISPLAY)` and passes the compact UI tree JSON to
  `LLMClientService`.
- The tree lists up to **60** clickable/editable/text/scrollable nodes with real
  screen bounds (and class, text/description, flags). The prompt asks the model
  to prefer node-index taps: `{"action":"tap","node":N}` — node centers are real
  screen pixels and are used as-is (no image scaling). Node support covers
  `tap`/`click`, `long_press`, `double_tap` and tap-like batch steps; other
  gestures stay coordinate-based.
- When a non-empty tree is present, the remote screenshot is downscaled to
  **768 px** instead of 1024 px (node taps do not need the extra image detail);
  on-device already used 768 px.
- **Fallback**: invalid/empty tree, an unparsable tree, accessibility not
  connected, or the toggle off → the previous screenshot-only path (1024 px
  remote, 768 px local) with **no** UI-tree prompt section. If a node index is
  invalid the action falls back to `x`/`y`; if those are also missing it is
  ignored (the app never guesses a tap).
- **Requires accessibility**: the tree comes from
  `TextInputAccessibilityService` in the app process. Shizuku/Root worker
  processes have no accessibility connection, so without the app's accessibility
  service enabled the tree is empty and the hybrid path degrades to
  screenshot-only. Verify with logcat `UI tree dump: …` and `Round prep: …`.
- **Not yet device-verified**: node prompt/tap accuracy and the UI-tree toggle
  have not been exercised on a device yet.

## Local interaction features

Ported from the local ROM tree and kept on `wip/WP2`:

- **Task confirm / guessed plan**: when you submit a task from the chat screen,
  the fast model first decides whether it is ambiguous. If so, a **Confirm task**
  dialog shows its question and guessed plan, plus a notes field pre-filled with
  your previous notes. **Start task** saves those notes as `task_hint` and
  starts; **Cancel** starts nothing. If the intent check errors or takes longer
  than 6 s, the task starts without confirmation (fail-open).
- **Task Notes (`task_hint`)**: Settings → **Task Notes (extra instructions)** /
  **Edit Task Notes** (also set from the task-confirm dialog). The text is
  appended to every prompt as `User's extra notes (must follow): …`, e.g. which
  game daily task or button positions to use.
- **`ask_user`**: the model may ask one short clarifying question
  (`{"action":"ask_user","question":"…"}`). `AskUserActivity` shows it with an
  **Answer & continue** field and a **Skip** button; the answer/skip is fed back
  as an observation. Limits: at most 3 asks per task, 180 s timeout, and
  pause/stop/takeover cancels the dialog. Launching the activity from the
  service relies on background-activity-launch being allowed (not yet verified
  on hardware).
- **Interrupt-bar phase icon**: the bar glyph reflects **observing**,
  **thinking** and **acting** phases (including batch and device actions), so
  you can tell at a glance whether the model is reasoning or injecting input.

## Screenshots

| Chat / tasks | Executing | Interrupt (3 taps on the top bar) |
|---|---|---|
| ![chat](demo_screens/01_chat_idle.png) | ![executing](demo_screens/02_executing_en.png) | ![interrupt](demo_screens/03_interrupt_dialog_en.png) |

More in [`demo_screens/`](demo_screens/).

## Setup (first run)

1. Flash a build containing the app (see [Build](#build)), or install the
   standalone APK on a rooted / Shizuku-enabled device, then open the app from
   the launcher and tap **"AI Assistant Settings"** (from the conversation list
   or the chat header).
2. **Privileged backend**: system builds run in-process. For standalone builds,
   open **Privileged Backend** in Settings; if it is not ready, install/start
   Shizuku (or make `su` available), then tap **Refresh / Authorize Backend**
   and grant Shizuku's permission when asked. Use **Privileged Backend Mode** to
   force a transport if needed.
3. **Overlay permission** (standalone builds): tap **Grant Overlay Permission**
   (or enable *Display over other apps* in system settings) so the interrupt bar
   and pause dialog can be shown.
4. **Accessibility** (optional, recommended): enable the **AIPhoneAssistant
   text input** accessibility service in system settings. It improves text
   input and supplies the UI tree for Step 2.4; without it the UI tree falls
   back to screenshot-only.
5. Set **LLM Endpoint** — any OpenAI-compatible `/v1/chat/completions` URL:
   - OpenAI: `https://api.openai.com/v1/chat/completions` (model `gpt-4o`)
   - Zhipu: `https://open.bigmodel.cn/api/paas/v4/chat/completions` (model `glm-4v-plus`)
   - Local: `http://192.168.1.100:11434/v1/chat/completions` (Ollama, vLLM, ...)
6. Set **Model** and **API Key** (leave the key empty for local servers).
   Builds that include the optional on-device backend can set **Backend** to
   *On-device* to run Gemma 4 on the phone instead — see
   [On-device model](#on-device-model-gemma-4-e2b-via-litert-lm).
7. Tap **Test Connection** — it sends a text-only ping and toasts the result.
8. Set a **Task** (and optional **Task Notes**), e.g. *“打开设置并调高亮度”* or
   *"open the browser and search for the weather"*.
9. Flip **Enable AI Assistant**. A foreground-service notification appears;
   the assistant now acts whenever the screen changes meaningfully.

Everything is stored in the app's `SharedPreferences`
(`/data/user/0/com.android.aiphoneassistant/shared_prefs/ai_phone_assistant.xml`
when running as system uid; in standalone mode under the app's own data dir) and
is re-read on every request, so you can change the task or endpoint while it
runs. Clearing the task makes the assistant idle.

## On-device model (Gemma 4 E2B via LiteRT-LM)

Optional, **off by default**. With **Backend = On-device**, the same prompt and
screenshot are run locally by
[LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) **0.21.0** on LiteRT
**2.5.0**, so no network is needed. Builds without it are remote-only: no
Backend rows in Settings, and none of the runtime (~22 MB `.so` plus
Kotlin/gson jars) in the APK.

Enable it at build time:

- Standalone: `WITH_LITERTLM=1 tools/build-apk.sh` (**JDK 25+ and build-tools
  ≥ 37** — LiteRT-LM 0.21.0 ships Java 25 bytecode, class version 69). CI
  publishes this variant as `AIPhoneAssistant-litertlm.apk` (system) and
  `AIPhoneAssistant-standalone-litertlm.apk` (standalone).
- Tree build: `WITH_LITERTLM=1 bash build.sh ...`. The product makefile (e.g.
  `device.mk`) must also set
  `$(call soong_config_set,aiphoneassistant,with_litertlm,true)`.

The remote-only builds remain compatible with JDK 21+ and build-tools ≥ 35.

The backend code lives in `src-litertlm/`. `tools/fetch-litertlm.sh` downloads
the pinned runtime into `libs/` (gitignored): `litertlm-android:0.21.0`
(`liblitertlm_jni.so`, Java 25 bytecode), `litert-ynnpack:2.5.0`
(`libLiteRt.so`) and `litert-gpu:2.5.0` (`libLiteRtClGlAccelerator.so`) — the
three JNI libraries are stored uncompressed and 16 KB-aligned in the APK.
`tools/fetch-npu-libs.sh` pins the optional Qualcomm NPU dispatch libraries
from Google's official Maven instead of the old third-party source.

The model is not in the APK. Download
[`gemma-4-E2B-it.litertlm`](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm)
(~2.6 GB, Apache-2.0, not gated) and copy it into the app's private storage.
`adb root` is required:

```bash
adb push gemma-4-E2B-it.litertlm /data/local/tmp/
adb shell 'd=/data/user/0/com.android.aiphoneassistant/files/models; mkdir -p $d && \
  mv /data/local/tmp/gemma-4-E2B-it.litertlm $d/ && chown -R system:system $d && restorecon -R $d'
```

That path is the default **On-device Model File**; change it in Settings to use
another `.litertlm`. **On-device Accelerator** offers NPU (Hexagon,
experimental; falls back to GPU/CPU), GPU (OpenCL; falls back to CPU) and CPU;
NPU library location is configurable (`NPU Library Dir`). The model is loaded
on the first request (seconds), kept resident while the service runs, and
unloaded when it stops. Expect roughly 5–7 tok/s decode and tens of seconds per
round on a Snapdragon 865 (WP1 measurement; not re-measured on WP2), and up to
~3.6 GB RAM peak on image turns.

## LLM response format

The model must answer with a single JSON object:

```json
{"action": "tap", "x": 540, "y": 1200}
{"action": "tap", "node": 3}
{"action": "swipe", "x": 540, "y": 1600, "endX": 540, "endY": 400, "durationMs": 300}
{"action": "long_press", "x": 540, "y": 1200, "durationMs": 800}
{"action": "long_press", "node": 2, "durationMs": 800}
{"action": "scroll", "x": 540, "y": 1200, "deltaY": -400}
{"action": "key_press", "key": "BACK"}
{"action": "text_input", "text": "hello world"}
{"action": "open_app", "app": "微信", "uri": "weixin://"}
{"action": "list_apps", "query": "chat"}
{"action": "ask_user", "question": "Which account should I use?"}
{"action": "wait", "durationMs": 1000}
{"action": "none"}
```

- Coordinates are in the pixel space of the image the model received (stated
  in the prompt) and are rescaled to screen coordinates automatically.
- **`node`** (Step 2.4): when a UI tree is present in the prompt, `tap`/`click`,
  `long_press` and `double_tap` (and tap-like batch steps) may address a listed
  node index instead of `x`/`y`; its real-screen center is used directly. A
  node that is not in the prompt falls back to `x`/`y` if present, otherwise the
  action is ignored. Swipe/drag/scroll remain coordinate-based.
- Key names: `BACK`, `HOME`, `APP_SWITCH`, `ENTER`, `DEL`, `SPACE`, `TAB`,
  `DPAD_UP/DOWN/LEFT/RIGHT`, `VOLUME_UP/DOWN/MUTE`, `POWER`, ...
- **`open_app`** launches an installed app by display name or package, and
  optionally at a deep-link URI. It resolves through the on-device catalogue
  (`AppCatalog`) instead of hunting for the launcher icon, so it also works
  when the icon is on a different home screen. A failed launch is reported
  back to the model in the next prompt.
- **`list_apps`** answers with a compact inventory of the installed apps:
  package, version, whether it is launchable, the URI schemes it handles
  (deep links, e.g. `weixin://dl/...`), the share MIME types it accepts and
  its launcher shortcuts. Use it when the app name is unclear. The full
  inventory (including intent targets and component names) is written as
  JSON by *Settings → Dump App Catalog (JSON)*.
- **`ask_user`** asks you a clarifying question (see
  [Local interaction features](#local-interaction-features)); it is not
  allowed inside batch steps.
- Malformed answers or actions with missing coordinates are ignored — the
  app never guesses a default tap position.

> **Provider note.** Any OpenAI-compatible `/v1/chat/completions` endpoint
> works. *Settings → Choose Provider* fills the fields for DeepSeek
> (`deepseek-flash`, which accepts images in the same `image_url` shape this
> app sends) or OpenAI (`gpt-4o`). Endpoint, model and key stay editable, so
> Qwen, GLM, vLLM, Ollama and friends work too.

## Required permissions (signature-level)

| Permission | Purpose |
|------------|---------|
| `android.permission.READ_FRAME_BUFFER` | `WindowManager.captureDisplay()` |
| `android.permission.CAPTURE_VIDEO_OUTPUT` | mirror `VirtualDisplay` fallback |
| `android.permission.CAPTURE_SECURE_VIDEO_OUTPUT` | not used by default (secure layers stay black) |
| `android.permission.INJECT_EVENTS` | `InputManager.injectInputEvent()` |

Granted via `privapp-permissions-aiphoneassistant.xml`; the app must be
platform-signed (`certificate: "platform"` in Android.bp) and installed in
`/system/system_ext/priv-app/`.

The manifest also declares:

- `INTERNAL_SYSTEM_WINDOW` — status-bar-type interrupt bar in system builds
  (falls back to `SYSTEM_ALERT_WINDOW` / `TYPE_APPLICATION_OVERLAY`).
- `SYSTEM_ALERT_WINDOW` — overlay fallback, and the required "Display over
  other apps" grant for standalone builds.
- `POST_NOTIFICATIONS` — foreground/status notification (runtime permission on
  Android 13+; the conversation list asks for it on launch).
- `WRITE_SECURE_SETTINGS` — auto-enabling the accessibility service in system
  builds.
- `moe.shizuku.manager.permission.API_V23` — required for Shizuku to deliver
  its binder to the app.
- Both `ShizukuProvider` and `PrivilegedBridgeProvider` are protected by
  `android:permission="android.permission.INTERACT_ACROSS_USERS_FULL"` in the
  manifest, so only the Shizuku server / root worker (system, shell or root
  callers) can deliver a binder to them.

In **standalone** builds the signature-level permissions above are declared but
not granted (the app runs as a normal uid); capture/input/panel operations go
through the Shizuku or Root worker instead, and overlay/a11y permissions are
user-granted.

## Build

Paths below are relative to this repo; `$TREE` is your LineageOS source tree.

### 1. Standalone APK (no AOSP tree)

```bash
tools/build-apk.sh                                 # system mode -> out/AIPhoneAssistant.apk
BUILD_MODE=standalone tools/build-apk.sh           # normal app  -> out/AIPhoneAssistant-standalone.apk
WITH_LITERTLM=1 tools/build-apk.sh                 # + on-device LLM backend
BUILD_MODE=standalone WITH_LITERTLM=1 tools/build-apk.sh
```

Toolchain:

- **Remote-only builds**: JDK **21+** and Android SDK build-tools **≥ 35**.
- **`WITH_LITERTLM=1`**: JDK **25+** and build-tools **≥ 37** (LiteRT-LM 0.21.0
  ships Java 25 bytecode and requires the newer `d8`/`aapt2`).
- `aapt2`, `aidl`, `d8`, `zipalign`, `apksigner` are resolved from `BUILD_TOOLS`
  or the newest `$ANDROID_HOME/build-tools/*`, else `PATH`; make sure the
  selected JDK's `bin/` is on `PATH` (or set `JAVA_HOME`) because `d8` and
  `apksigner` invoke `java` from `PATH`.
- The script downloads pinned inputs into `.cache/` (hidden-API framework jar,
  public AOSP *test* platform key, Shizuku jars via `tools/fetch-shizuku.sh`,
  and LiteRT-LM runtime via `tools/fetch-litertlm.sh` when enabled), verifies
  their SHA-256, then runs aapt2 → aidl → javac → d8 → zipalign → apksigner.
  `libs/` and `.cache/` are gitignored.

Outputs: each variant writes a `.sha256` sidecar next to the APK. Because both
LiteRT-LM variants write the base `out/AIPhoneAssistant*.apk` names, CI renames
them to `AIPhoneAssistant-litertlm.apk` and
`AIPhoneAssistant-standalone-litertlm.apk` (the remote builds run last, so the
base names are the remote-only variants).

CI (`.github/workflows/build.yml`) installs JDK 25 and build-tools 37.0.0, runs
`tools/run-tests.sh`, builds all four variants, uploads them as artifacts and
attaches them to GitHub Releases on `v*` tags.

Limits to know about:

- The APK is signed with the **public AOSP test platform key**. It installs
  (`adb install -r`) only over builds signed with that key — the default for
  self-built LineageOS, **not** official LineageOS builds.
- The **system** APK alone is not a working install. The first install needs
  the privileged-app setup — `/system_ext/priv-app/` placement,
  `privapp-permissions-aiphoneassistant.xml` and the SELinux policy
  (`sepolicy/`) — which comes from [WD40](https://github.com/AgentVis-OS/WD40).
  Releases include these files as `aiphoneassistant-integration.tar.gz`.
- **Image inclusion is opt-in per product**: the product makefile (e.g.
  `device/<vendor>/<device>/device.mk`) must add
  `PRODUCT_PACKAGES += AIPhoneAssistant privapp-permissions-aiphoneassistant`.
  The local `caihong` `device.mk` does not currently list them, so the Soong
  module builds but is not baked into that image until the device makefile is
  updated.
- The **standalone** APK installs like a normal app, but needs Shizuku or Root
  (and, for the interrupt bar/dialog, the "Display over other apps" grant).

### 2. Pure-JVM tests (no device / emulator)

```bash
BUILD_TOOLS="$ANDROID_HOME/build-tools/37.0.0" tools/run-tests.sh
```

`tools/run-tests.sh` compiles every production source (including AIDL-generated
classes and the Shizuku/Root backends) and runs the pure-JVM test harness:
96 tests covering URI-scheme safety, `FrameChangeDetector` timing,
`extractDecisionJson`, UI-tree parsing/node resolution, overlay/steering policy,
backend selection and the local-feature parsers. It downloads pinned
`android-35-hidden-api.jar` and `json-20240303.jar` into `.cache/`, and fetches
the Shizuku jars via `tools/fetch-shizuku.sh` (cached in `.cache/shizuku`), on
first run; cached runs are offline. It uses `aapt2`/`aidl` from build-tools
when available (a compile-only fallback `R.java` is generated if `aapt2` is
missing, but `aidl` is required). It needs JDK 17+ (21/25 recommended) and no
Android runtime.

### 3. Incremental repack on an existing build

For development once a tree has been built once, see [AGENTS.md](AGENTS.md)
(~2 minutes, `adb install -r`).

### 4. Full image build

```bash
bash build.sh "$TREE" lineage_lmi-ap3a-userdebug
```

Syncs the sources into `$TREE/packages/apps/AIPhoneAssistant` (fetching the
pinned Shizuku jars, plus LiteRT-LM when `WITH_LITERTLM=1`) and builds with
the tree's toolchain; details in [BUILD_INTEGRATION.md](BUILD_INTEGRATION.md).
To include the module in the image, the product makefile must also list
`PRODUCT_PACKAGES += AIPhoneAssistant privapp-permissions-aiphoneassistant`
(the local `caihong` `device.mk` does not list them yet).
SELinux rules cannot be pushed at runtime — after changing
`sepolicy/*/aiphoneassistant.te` do a full image build and flash.

## Known limitations

- **WP2 on-device verification NOT RUN**: no adb device was attached while WP2
  was implemented. System-mode regression, Shizuku/Sui user service, Root
  `app_process` worker, standalone install, overlay/IME behavior, UI-tree tap
  accuracy, `ask_user` background launch and the task-confirm dialog are all
  unverified on hardware.
- **Soong/R8 coverage**: the `Android.bp` module build (AIDL, Shizuku
  `java_import`s, R8 shrink, `proguard.flags`, signapk, dexpreopt) passed on
  the local `caihong` tree at commit `03c2a73` (`BUILD_RC=0`, APK 489,101 B,
  sha256 `d0ee26af…`). The Step 2.4 commit `b40de86` and `with_litertlm=true`
  Soong config still need a tree build; the four `tools/build-apk.sh` variants
  are the only builds covering `b40de86` so far.
- **Product inclusion is not automatic**: `PRODUCT_PACKAGES +=
  AIPhoneAssistant privapp-permissions-aiphoneassistant` must be added to the
  device/product makefile; the local `caihong` `device.mk` does not list them
  yet.
- **Shizuku/Sui runtime is unverified**: Shizuku started via adb (shell uid)
  depends on the ROM granting shell `READ_FRAME_BUFFER`/`INJECT_EVENTS`/
  `CAPTURE_VIDEO_OUTPUT`; Shizuku's user service has no accessibility
  connection (text input/UI tree prefer the app-process accessibility service);
  permission prompts and reconnect behavior are device-specific.
- **Root runtime is unverified**: `su` discovery and the root worker's
  `ContentResolver.call` handshake with `PrivilegedBridgeProvider` were not
  exercised on a device; a ROM where that fails would time out (Shizuku/Root
  fallback order in `Auto` still applies). Root workers rely on `su` prompts
  and hidden-API exemptions in `app_process`.
- **UI tree needs the accessibility service**: without it the dump is empty and
  the hybrid path falls back to screenshot-only; the tree covers at most the 60
  highest-priority nodes; node indexes are valid for tap-like actions only.
- **Overlay/IME behavior unverified**: the standalone overlay fallback needs
  "Display over other apps"; IME resizing in a focusable overlay, fallback-bar
  coordinates (cutouts/landscape) and focus return need a device check. On
  Android 13+ without `POST_NOTIFICATIONS` the notification Continue action may
  be hidden.
- **`ask_user` and task-confirm edge cases**: background activity launch for
  `AskUserActivity` may be blocked on some ROMs; the ask loop waits up to 180 s
  (paused/stopped/timed out cancels it) and allows 3 asks per task. The task
  confirm dialog fails open after a 6 s intent-check timeout.
- **`text_input` types keyboard events** (or accessibility `ACTION_SET_TEXT` /
  clipboard when available): ASCII/Latin text is most reliable; Chinese/emoji
  input depends on accessibility or the clipboard path and is not guaranteed.
- **Secure (FLAG_SECURE) screens capture as black** by design — banking apps,
  DRM video etc. appear black to the model. The app declares
  `CAPTURE_SECURE_VIDEO_OUTPUT`, but the capture path does not request secure
  layers by default; enabling them would need a code change and would send that
  content to your LLM endpoint.
- **One action per analysis round**; complex flows take several
  capture→analyze→act cycles (typically a few seconds each).
- The overlay ("thinking" tint + "acting" ripple) needs
  `SYSTEM_ALERT_WINDOW`, which preinstalled apps get automatically.

## Security considerations

⚠️ **This app has full device control**: it can read everything on screen and
inject any input, as the system uid (system build) or through Shizuku/Root
(standalone). Treat it as a powerful automation agent:

- Run it only on a device you control, ideally a test device.
- Prefer a **LAN or self-hosted LLM endpoint** — every analyzed screenshot is
  sent to the configured endpoint (JPEG, ≤1024 px; ≤768 px when a UI tree is
  attached).
- The API key sits in plain-text SharedPreferences (system-uid readable; in
  standalone mode readable by the app's own uid, and by root).
- It is disabled by default and only starts on boot if you enabled it.
- Shizuku and Root grant the app the same capture/input power as a system
  install; the root worker is launched only on demand and exits when the app
  binder dies.

## Troubleshooting

```bash
# Follow what the assistant is doing (backend, overlay, LLM, UI tree)
adb logcat -s AIPhoneAssistant AIPhoneAssistant.Backends AIPhoneAssistant.Shizuku \
               AIPhoneAssistant.Root AIPhoneAssistant.RootWorker \
               AIPhoneAssistant.PrivilegedWorker AIPhoneAssistant.Overlay \
               AIPhoneAssistant.Dialog AIPhoneAssistant.Bar AIPhoneAssistant.LLM \
               AIPhoneAssistant.Detector AIPhoneAssistant.A11yText AIPhoneAssistant.Boot

# Check the signature/priv permissions actually got granted (system builds)
adb shell dumpsys package com.android.aiphoneassistant | grep -E "READ_FRAME_BUFFER|INJECT_EVENTS|CAPTURE_VIDEO"

# SELinux denials (capture/input silently failing on enforcing builds)
adb shell dmesg | grep avc | grep system_app
# then generate rules with audit2allow as described in SEPOLICY.md
```

- **Privileged Backend stays Unavailable** (standalone) → make sure Shizuku is
  installed and running (or `su` works), then tap **Refresh / Authorize
  Backend**; check logcat for `Backends` / `Shizuku` / `Root`.
- **Interrupt bar or pause dialog never appears** (standalone) → grant
  *Display over other apps* via Settings → **Grant Overlay Permission**.
- **UI tree never shows in prompts** → enable the **AIPhoneAssistant text input**
  accessibility service; check for `UI tree dump:` in logcat. Without a tree
  the screenshot-only path is used (by design).
- **Captures return null** → check `READ_FRAME_BUFFER` grant / backend state and
  SELinux (system builds), or Shizuku's privilege (shell vs root) / Root worker
  logs (standalone).
- **No LLM calls** → endpoint or task not set (the loop idles until both are
  configured); check for `LLM analysis error` in logcat.
- **Taps land in the wrong place** → make sure your model returns coordinates
  in image pixel space (or a valid UI-tree `node` index); if a model ignores the
  stated image size, try a stronger vision model.
- **`ask_user` dialog does not appear / notification lacks Continue** →
  check *Display over other apps* and, on Android 13+, notification permission.

## License

Copyright (C) 2026 The AgentVisOS Project

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License. The full license text is in the
[LICENSE](LICENSE) file.
