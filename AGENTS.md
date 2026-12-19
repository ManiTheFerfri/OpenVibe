# AGENTS.md — AI Contributor & Engineering Guide for OpenVibe

> **Purpose:** Authoritative engineering handbook for AI coding agents (Claude Code, Codex, Antigravity, Cursor, Gemini CLI, etc.) and human contributors working on **`ManiTheFerfri/OpenVibe`**. Read this before editing code, running tests, or opening a pull request.
>
> **Precedence rule (`AGENTS.md` vs. `android/AGENTS.md`):**
> - **This root `AGENTS.md` is authoritative for OpenVibe.**
> - `android/AGENTS.md` is retained from the upstream `anomalyco/opencode-mobile` fork strictly as a style reference when editing inherited `ai.opencode.*` modules (TCA `Store`/`Reducer`, `DependencyValues`, `AppLog`, `OpenCodeTheme`, `TestIsolationRule`, `WireFixture`). Wherever `android/AGENTS.md` conflicts with this file (for example: "no web views as the app shell", `../ios` parity, `scripts/check.sh`, Firebase Messaging, voice features, or `OpenCode_API_36`), **this root `AGENTS.md` always wins**.
>
> **Sources of Truth (check these files rather than assuming counts or versions):**
> - **Module graph:** `android/settings.gradle.kts`
> - **SDK / build-tools / JDK / lint pins:** `android/build-logic/src/main/kotlin/OpenCodePlugins.kt`
> - **Library & plugin versions:** `android/gradle/libs.versions.toml`
> - **App version (`OPENVIBE_VERSION_CODE` / `OPENVIBE_VERSION_NAME`):** `android/gradle.properties`
> - **Bundled guest runtime pins & SHA-256s (`opencode`, `node`, `@openchamber/web`):** `rootfs-builder/build_rootfs.sh` & `android/app/src/*/assets/runtime/rootfs-*.meta`
> - **Bundled native PRoot / talloc pins:** `rootfs-builder/build_proot_ndk.py`
> - **Guest guardrail shims:** `rootfs-builder/overlay/opt/openvibe-shims/bin/` & `rootfs-builder/verify_elf_and_doc01.py`
> - **Room schema & tables:** `android/core/src/main/kotlin/ai/openvibe/android/core/database/OpenVibeCoreDatabase.kt` & `android/core/schemas/`
> - **DataStore preference keys:** `android/core/src/main/kotlin/ai/openvibe/android/core/preferences/OpenVibePreferencesRepository.kt`
> - **CI & release gates:** `.github/workflows/ci.yml` & `.github/workflows/release.yml`

---

## Table of Contents

1. [What OpenVibe Is](#1-what-openvibe-is)
2. [How OpenVibe Works (Runtime Architecture & Lifecycle)](#2-how-openvibe-works-runtime-architecture--lifecycle)
3. [Live Production Paths vs. Inherited/Legacy Paths](#3-live-production-paths-vs-inheritedlegacy-paths)
4. [Module & Directory Map](#4-module--directory-map)
5. [Two-Zone Security Model & Hardening Architecture](#5-two-zone-security-model--hardening-architecture)
6. [What You SHOULD Do (Patterns, Conventions & Architecture)](#6-what-you-should-do-patterns-conventions--architecture)
7. [What You MUST NOT Do (Hard Rules & Auto-Fail Regressions)](#7-what-you-must-not-do-hard-rules--auto-fail-regressions)
8. [Hard-Won Platform, Android & Testing Gotchas](#8-hard-won-platform-android--testing-gotchas)
9. [Build, Test & Verification Playbook (Commands & Stop Conditions)](#9-build-test--verification-playbook-commands--stop-conditions)
10. [Rootfs Builder, PRoot NDK & 16-KB ELF Gates](#10-rootfs-builder-proot-ndk--16-kb-elf-gates)
11. [CI/CD, Versioning, Licensing & Release Gates](#11-cicd-versioning-licensing--release-gates)

---

## 1. What OpenVibe Is

**OpenVibe** (`ai.openvibe.android`) is a self-contained, offline-capable **Android coding agent workspace** that runs **OpenChamber Mobile** (`@openchamber/web`) and **OpenCode** directly on-device inside a hardened **Debian (`trixie`) PRoot** user-space Linux environment — plus optional authenticated connections to **remote OpenChamber workstations**.

Key properties of the product:
- **Zero runtime `npm install` or root required:** The APK bundles `libproot.so` + `libproot_loader.so` (`termux/proot` + static `libtalloc`, pinned in `rootfs-builder/build_proot_ndk.py`) and a deterministic `rootfs-<abi>.tar.zst` containing Debian (`trixie`), Node.js LTS, `@openchamber/web`, `node-pty`, and compiled `opencode` (with embedded Bun), all pinned with SHA-256 verification in `rootfs-builder/build_rootfs.sh`.
- **Native Android Control Room + Pooled OpenChamber Mobile WebView:** A Jetpack Compose Control Room (`HomeScreen`, `WebScreen`, `SettingsScreen`) manages engine boot, direct phone storage folders, API provider secrets, Git/SSH credential brokering, remote chambers, diagnostics, and autonomous updates, while rendering OpenChamber's `/mobile.html` inside `MULTI_PROFILE`-isolated Android `WebView`s (`OpenChamberWebViewPool`).
- **Direct Phone Storage + Private POSIX Sandbox:** Uses Android All Files Access (`MANAGE_EXTERNAL_STORAGE`) to bind-mount `/storage/emulated/0/OpenVibe/projects` (or any local folder picked via `OpenDocumentTree`, resolved to its real POSIX path) straight into PRoot with FUSE-safe Git defaults (`fileMode = false`, `symlinks = false`, `createObject = rename`), plus a guest-private `~/projects-private` directory for POSIX/symlink-heavy repositories.
- **Hardened Android Host Control Plane (Zone 1):** Android Keystore AES-256-GCM vault, loopback API resilience & constitution-injection proxy, zero-buffering Git HTTPS proxy, `AF_UNIX` credential/SSH-agent brokers (`SO_PEERCRED`), `specialUse` Foreground Service, thermal hysteresis self-mitigation, LMKD crash forensics, Room + `BundledSQLiteDriver` persistence, and ECDSA P-256 self-updating via GitHub Releases.
- **Platform baseline:** **`minSdk = 33`** (Android 13 minimum compatibility floor; `compileSdk`/`targetSdk` pinned in `OpenCodePlugins.kt`), **64-bit only** (`arm64-v8a` production, `x86_64` emulator dev; 32-bit `armeabi-v7a` is unsupported), full English (`en`) and Persian RTL (`fa-IR`) localization (`appLanguages` in `android/app/build.gradle.kts`).

---

## 2. How OpenVibe Works (Runtime Architecture & Lifecycle)

### 2.1 High-Level Runtime Topology

```text
┌──────────────────────────────────────────────────────────────────────────────┐
│ ZONE 1 — TRUSTED ANDROID HOST CONTROL PLANE (Kotlin / JVM / Compose)        │
│                                                                              │
│  MainActivity -> AppView (embeddedLocalMode=true) -> OpenVibeControlRoomShell│
│    ├── HomeScreen     (engine status, workspaces, local/remote chambers, log)│
│    ├── WebScreen      (>=48dp top bar, progress, accessory bar, WebView host)│
│    └── SettingsScreen (API profiles, Git PAT, Remote Chambers, Updater sheet)│
│                                                                              │
│  OpenChamberWebViewPool (MutableContextWrapper(appContext) + MULTI_PROFILE)  │
│    ├── "openvibe-local"           -> http://127.0.0.1:<4197>/mobile.html     │
│    │     • Origin-locked WebMessageListener (frozen window.OpenVibeBridge)   │
│    │     • Direct host-disk /assets/* fast-path (bypasses PRoot HTTP)        │
│    └── "openvibe-remote-<sha16>"  -> https://<remote-chamber>/mobile.html    │
│          • WebSessionAuthenticator (POST /auth/session, isolated cookies)    │
│          • Zero native JS bridge exposed                                     │
│                                                                              │
│  OpenVibeEngineCoordinator (Authoritative Live Runtime Coordinator)          │
│    ├── DirectPhoneStorageManager  (MANAGE_EXTERNAL_STORAGE + POSIX resolver) │
│    ├── EngineBootstrapController  (AssetRootfsVerifyAndExtractor + Seccomp)  │
│    ├── EngineForegroundService    (specialUse FGS, WakeLock/WifiLock, notif) │
│    ├── GuestConfigSynthesizer     (writes 0444 opencode.json, 0 raw secrets) │
│    ├── SafeGuestFileIo            (O_NOFOLLOW|O_NONBLOCK, fchmod pre-rename) │
│    ├── DnsResolverSynchronizer    (atomic guest /etc/resolv.conf sync)       │
│    ├── HostResilienceInterceptor  (127.0.0.1:4097 — Vault auth + guardrails) │
│    ├── HostGitHttpProxy           (127.0.0.1:4098 — PAT injection + SSRF)    │
│    ├── HostCredentialHelperServer (AF_UNIX broker.sock — ovgit_ 10m tokens)  │
│    ├── SshAgentBridgeServer       (AF_UNIX ssh-agent.sock — ECDSA P-256)     │
│    ├── OpenChamberServerManager   (PRoot process supervisor + /health probe) │
│    └── LmkdForensicsCollector     (cold-start crash exit reason notices)     │
│                                                                              │
│  App-Scoped Infrastructure (OpenCodeApplication.startUp())                   │
│    ├── EncryptedCredentialsVault  (AndroidKeyStore AES-256-GCM + slot AAD)   │
│    ├── OpenVibeCoreDatabase       (Room + BundledSQLiteDriver, CHECK trigs)  │
│    ├── OpenVibePreferencesRepository (DataStore preferences)                 │
│    ├── RemoteChamberStore         (encrypted catalog + Vault passwords)      │
│    ├── StorageRetentionPruner     (file-before-row cleanup in /openvibe)     │
│    ├── ThermalMonitorRepository   (Schmitt-trigger thermal self-mitigation)  │
│    ├── WorkspaceLockCoordinator   (synchronous <1ms cold-start lock restore) │
│    └── UpdaterCoordinator + :updater (4-gate ECDSA P-256 GitHub updater)     │
└───────────────────────────────┬──────────────────────────────────────────────┘
                                │  ptrace / AF_UNIX (0600, SO_PEERCRED) /
                                │  127.0.0.1 loopback (constant-time token)
┌───────────────────────────────▼──────────────────────────────────────────────┐
│ ZONE 2 — UNTRUSTED GUEST COMPUTE PLANE (PRoot + Debian trixie)               │
│                                                                              │
│  libproot.so + libproot_loader.so (16-KB ELF aligned, Patch B -EROFS)        │
│    • /run/openvibe-config (READ-ONLY via Patch B):                           │
│        opencode.json (0444), OPENVIBE_RUNTIME_RULES.md, .openchamber-ui-pw   │
│    • /bin/sh -c reads 0400 password file -> exec node @openchamber/web serve │
│        NODE_OPTIONS=--require /opt/openvibe/android-shim.cjs                 │
│        /etc/openchamber/policy.json -> /opt/opencode/bin/opencode            │
│    • /opt/openvibe-shims/bin/* (exit-126 shims blocking docker/compilers)    │
│    • /opt/openvibe-shims/git-credential-openvibe -> /run/openvibe-cred/      │
│    • Bind-mounted workspace: ONLY the selected project directory (least-priv)│
└──────────────────────────────────────────────────────────────────────────────┘
```

### 2.2 Cold-Start & Local Engine Boot Sequence
1. **`OpenCodeApplication.onCreate()` / `startUp()`:**
   - Guarded by `Process.isIsolated()` (prevents WebView sandbox crashes).
   - Installs root `DependencyValues` (`VoiceAvailability = false`, `UpdaterRuntimeConfig`, `OpenVibeCoreDatabase`, `WorkspaceLockCoordinator`, `OpenVibeEngineCoordinator`, `UpdaterCoordinator`, `ThermalMonitorRepository`, etc.).
   - Synchronously restores persisted workspace lock state (`< 1 ms` via `PersistedLockStore.readSynchronousState()`).
   - Starts `StorageRetentionPruner` against `File(filesDir, "openvibe")` off-main.
   - Wires `AppPhases` → `EngineControlBridge.isAppInForeground` and `ThermalMonitorRepository` start/stop.
   - Wires `EngineControlBridge.postUpdateMigrationHandler` → `PostUpdateMigrationOrchestrator`.
2. **Engine Startup (`OpenVibeEngineCoordinator.ensureLocalEngineRunning()`):**
   - Resolves selected workspace via `DirectPhoneStorageManager` on `Dispatchers.IO` (falls back to `~/projects-private` if All Files Access is not granted).
   - Runs `EngineBootstrapController.ensureReady()`:
     - `AssetRootfsVerifyAndExtractor` verifies existing manifest (`abi`, `sha256`, `canExecute()` on `opencode`/`node`, `openchamber_bundled_version`), or performs single-pass `DigestInputStream(SHA-256) → ZstdInputStream → TarArchiveInputStream` extraction into `rootfs_staging/` with `StatFs` `1.35× + 500 MiB` headroom check, two-step symlink escape defense, and atomic `Os.rename` promotion.
     - `ProotSeccompSelfTester` verifies kernel `>= 3.18`, `ARM64` `HWCAP_CRC32`, Stage A (`/bin/true`) and Stage B (`opencode --version` + `node -e`), automatically falling back to `PROOT_NO_SECCOMP=1` on `SIGSYS` (`exit 159` / `Bad system call` / `signal 31`) and caching the result per `(Build.FINGERPRINT, verifiedRootfsSha256Hex)`.
   - Starts `EngineForegroundService` (`specialUse`) and atomically starts Zone-1 servers (`HostCredentialHelperServer`, `HostGitHttpProxy` capturing its actual bound port, `SshAgentBridgeServer`, `HostResilienceInterceptor`) inside `try/catch` with `teardownProxiesLocked()` on error.
   - Synthesizes read-only `/run/openvibe-config/{opencode.json, OPENVIBE_RUNTIME_RULES.md}` (`GuestConfigSynthesizer`) with **zero raw BYOK secrets** and writes FUSE-safe `/root/.gitconfig` via `SafeGuestFileIo`.
   - `OpenChamberServerManager` launches `libproot.so` using `OpenChamberLaunchSpecBuilder` (clears host env, keeps `PROOT_WITH_LIBANDROID_SHMEM` unset, passes `OPENCHAMBER_UI_PASSWORD` via a `0400` `O_NOFOLLOW` file read inside `/bin/sh -c` so no secret appears in argv), probes `GET /health` with adaptive backoff (`120 → 250 → 500 ms`, `16 KiB` cap, `MonotonicClock` deadline), validates `serverId`, and spawns a foreground-aware background health monitor (15s relaxed interval when backgrounded, resets `oomOrCrashCount` after 60s healthy uptime).
3. **WebView Rendering (`WebScreen` + `OpenChamberWebViewPool` + `WebSessionAuthenticator`):**
   - Acquires a pooled `OpenChamberWebView` backed by `MutableContextWrapper(applicationContext)`.
   - Configures `WebSessionProfiles.applyToWebView()` **before** registering `WebMessageListener` or `DocumentStartJavaScript`.
   - Authenticates via `WebSessionAuthenticator.authenticateSession()` (`POST /auth/session` with `Origin` header, strict redirect/cookie validation, bounded timeout executor), seeds isolated `CookieManager`, and loads `<baseUrl>/mobile.html`.

### 2.3 Canonical App-Private Directory Layout
**CRITICAL:** Do not mix `<filesDir>` and `<filesDir>/openvibe`. All runtime, rootfs, socket, update, and snapshot paths live under **`File(context.filesDir, "openvibe")`**:

```text
<filesDir>/
├── datastore/
│   ├── openvibe_preferences.preferences_pb   # OpenVibePreferencesRepository (see class for keys)
│   └── app-storage.preferences_pb            # Upstream storage
├── database/
│   └── openvibe_core.db (+ -wal, -shm)       # OpenVibeCoreDatabase (see android/core/schemas/)
├── security/
│   ├── openvibe_secrets.bin                  # EncryptedCredentialsVault (0700/0600, AES-256-GCM)
│   └── cred_catalog.json                     # Non-secret Git host + SSH pubkey metadata
└── openvibe/
    ├── rootfs/                               # Active Debian trixie + Node + OpenChamber + OpenCode
    ├── rootfs_staging/                       # Ephemeral extraction staging
    ├── migration/journal.json                # Atomic post-update rootfs swap journal
    ├── updates/                              # Downloaded .apk.part files
    ├── snapshots/<project_sha>/              # Frozen requests, active_turn.wal, undo_staging/
    ├── workspace/<project_uuid>/             # Internal workspace storage (SAF / legacy)
    └── runtime/
        ├── active_lock.state                 # <1 ms synchronous cold-start lock state
        ├── guest_home/                       # Bind-mounted as /root (incl. projects-private/, .gitconfig, .local/share/opencode/)
        ├── guest_config/                     # Bind-mounted RO as /run/openvibe-config (-EROFS)
        ├── proot_tmp/                        # Wiped on every boot (PROOT_TMP_DIR)
        ├── proc_fake/                        # Synthetic /proc/{stat,loadavg,uptime,version} (hidepid=2)
        ├── opencode_bridge/opencode.sock     # AF_UNIX (legacy/bridge mode, <=107 B sun_path)
        ├── cred_broker/broker.sock           # AF_UNIX (0600, SO_PEERCRED, NDJSON)
        └── ssh_agent/ssh-agent.sock          # AF_UNIX (0600, SO_PEERCRED, RFC draft-miller)
```

---

## 3. Live Production Paths vs. Inherited/Legacy Paths

OpenVibe started as a fork of `anomalyco/opencode-mobile`, built out its native Zone-1 stack, and then transitioned its primary UI shell to **OpenChamber Mobile WebView + Direct Phone Storage + Remote Chambers**. Knowing what is **live** vs. **legacy/shared** prevents wiring new work into unreachable screens:

| Area | **LIVE in Production (`HEAD`)** | **Inherited / Shared / Legacy (Do NOT Wire New App Features Here)** |
|---|---|---|
| **App UI Shell** | `OpenVibeControlRoomShell.kt` → `HomeScreen.kt`, `WebScreen.kt`, `SettingsScreen.kt` (in `:app`, `ai.openvibe.android.ui`) | `OpenVibeRootNavHost.kt`, `AdaptiveWorkspaceScaffold.kt`, upstream `SettingsView.kt`, `HomeView.kt`, `SessionView*.kt`, `:feature:drawer`/`session`/`transcript`/`composer`/`media` native screens (still compiled & unit-tested; keep green!) |
| **Runtime Coordinator** | `OpenVibeEngineCoordinator.kt` + `OpenChamberServerManager.kt` + `OpenChamberLaunchSpecBuilder.kt` | `EmbeddedEngineRuntimeController.kt` (legacy bridge controller; test-only in `EmbeddedEngineRuntimeControllerTests.kt`), `ProcessTreeSupervisor.kt`, `ProotCommandSpecificationBuilder.kt` (tested in bridge-mode suites) |
| **Workspace Storage** | `DirectPhoneStorageManager.kt` (`MANAGE_EXTERNAL_STORAGE` + POSIX `OpenDocumentTree` resolver) | `SafProjectRegistry.kt`, `FastDocumentsTreeScanner.kt`, `SafBidirectionalSyncEngine.kt`, `InternalWorkspaceFileObserver.kt` (SAF mirror primitives; kept tested and intact) |
| **Updater UI** | `UpdaterCoordinator.kt` (`:app`) + `AutonomousUpdateBottomSheet.kt` (`:feature:settings`) + `:updater` | Direct composable coroutine launching inside `SettingsView.kt` |
| **Voice** | **Permanently disabled** (`VoiceAvailability = false`, manifest stripped, WebRTC `.so` excluded, WebView voice denied/hidden) | `:feature:voice` (compiled library only; must never become reachable at runtime) |
| **Shared Design System & Infra** | `OpenCodeTheme`, `OpenCodeTypography` (`Vazirmatn` + `JetBrains Mono` + `LtrCodeSubtree`), `OpenCodeSurfaces`, `OpenCodeIcon`/`SFSymbol`, `HapticsClient`, `AppLog`, `DependencyValues` (`:core`), `WireFixture` (`:server`) | Upstream `Store`/`Reducer` TCA in `AppFeature*.kt` (used as root `AppView` host + upstream test suite) |

---

## 4. Module & Directory Map

See `android/settings.gradle.kts` for the authoritative Gradle module list:

| Module / Dir | Layer | Key Responsibilities & Entry Points |
|---|---|---|
| `:app` | Production Shell | `MainActivity`, `OpenCodeApplication`, `AppDependencies`, `AppView`, `EmbeddedAppShell`, `OpenVibeEngineCoordinator`, `UpdaterCoordinator`, `OpenVibeControlRoomShell`, `HomeScreen`, `WebScreen`, `SettingsScreen`, `OpenChamberWebView`, `OpenChamberWebViewPool`, `WebSessionAuthenticator`, `WebSessionProfiles`, `DeepLinkIntentRouter`, `PermissionDecisionBroadcastReceiver`, `verify16KbElfAlignment` task |
| `:core` | Zone-1 Primitives + Shared UI | `EncryptedCredentialsVault`, `OpenVibePreferencesRepository`, `RemoteChamberStore`, `AllowedOrigin`, `OpenVibeCoreDatabase` (`BundledSQLiteDriver`, schema in `android/core/schemas/`), `StorageRetentionPruner`, `AtomicFilePersistence`, `LockOrderTracker`, `MonotonicClock`, `ThermalMitigationRegistry`, `DeclaredStub`, `OpenVibeWorkspaceUiState`; upstream `DependencyValues`, `VoiceAvailability`, `HapticsClient`, `OpenCodeTheme`/`Typography` (fonts `jetbrains_mono_*`, `vazirmatn_*`), `AppLog`, `Store`/`Reducer`, `HapticsAuditTests` |
| `:engine` | Zone-1 PRoot & FGS Runtime | `AssetRootfsVerifyAndExtractor`, `ProotSeccompSelfTester`, `EngineBootstrapController`, `OpenChamberServerManager`, `OpenChamberLaunchSpecBuilder`, `OpenChamberPorts`, `ProotProcessScanner`, `SafeGuestFileIo`, `GuestConfigSynthesizer`, `DnsResolverSynchronizer`, `LoopbackPortAllocator`, `EngineLifecycleRepository`, `EngineForegroundService` (`specialUse`), `EngineControlBroadcastReceiver`, `NotificationDismissRestoreReceiver`, `BootRecoveryCheckReceiver`, `TelemetryNotificationController`, `EngineTelemetryMapper`, `OemBatteryRescueRouter`, plus legacy `ProotCommandSpecificationBuilder`/`ProcessTreeSupervisor`/`GuestPortScanner` |
| `:workspace` | Storage & Lock Layer | `DirectPhoneStorageManager` (live), `WorkspaceLockCoordinator`, `PersistedLockStore`, `EditorBufferPreTurnGate`, `ManualWorkspaceFileWriter`, `PauseAndEditReconciler`, `FastDocumentsTreeScanner`, `HeavyDependencyPolicyController`, `SafProjectRegistry`, `InternalWorkspaceFileObserver`, `DeferredSafDeltaQueue`, `SafContentChangeTracker`, `ThreeWayMerkleReconciler`, `SafBidirectionalSyncEngine` |
| `:resilience` | Zone-1 Proxies, SSRF, Vault Brokers & Thermal | `HostResilienceInterceptor`, `CustomEndpointSsrfGuard`, `FaultClassifier`, `PreFlushWalAndSnapshotStore`, `SystemPromptGuardrailInjector`, `HostGitHttpProxy`, `HostCredentialHelperServer`, `SshAgentBridgeServer`, `UnixSocketServerTransport`, `CredentialVaultCatalogStore`, `ThermalMonitorRepository`, `NetworkResilienceCoordinator`, `LiveReasoningPreviewRepository`, `PreviewLoopbackProxy` |
| `:recovery` | Crash Forensics & Recovery | `LmkdForensicsCollector` (live cold-start notices), `ContextSnapshotStore` (encrypted CRC32 WAL), `CrashWorkspaceAuditor`, `OpenCodeSqliteSessionInspector` (read-only WAL scratch copy), `ContinuationPromptBuilder`, `LmkdRecoveryCoordinator` |
| `:updater` | Autonomous GitHub Updater | `UpdateManifestPoller`, `UpdateSignatureVerifier` (4-gate ECDSA P-256), `ResumableApkDownloader`, `InstallPermissionCoordinator`, `PreUpdateEngineQuiescer`, `PackageInstallerSessionExecutor`, `UpdateInstallStatusReceiver`, `PackageReplacedReceiver`, `PostUpdateMigrationOrchestrator` (see `android/updater/src/main/kotlin/ai/openvibe/android/updater/`) |
| `:server` | OpenCode V2 Client & Wire Models | Upstream `OpenCodeClient`, `OpenCodeTransport`, `OpenCodeServer`, `WireDecoders`, `WireFixture` (`testFixtures`), plus OpenVibe `AfUnixBridgeSocketFactory` (`EmbeddedRoutingSocketFactory`) |
| `:feature:settings` | Settings & Update Sheet | Live `AutonomousUpdateBottomSheet`, plus `ApiProviderSettingsSheet`, `CredentialsVaultScreen`, `LegacyCredentialImportSheet`, upstream `SettingsFeature`/`SettingsView` |
| `:feature:{system,media,composer,transcript,drawer,session}` | Upstream & Native Feature Modules | Compiled, linted, and unit/instrumented tested (`PriorityStatusBannerStack`, `EngineTelemetryTopBar`, banners, `VirtualizedTerminalCanvas`, `LocalWebPreviewSheet`, `ManualCodeEditorScreen`, `SideBySideAndUnifiedDiffViewer`, `PromptComposerDock`, `InlinePermissionApprovalCard`, etc.); voice paths gated off |
| `:feature:voice` | Disabled Upstream Module | Compiled only; runtime disabled via `VoiceAvailability = false`; manifest services/permissions stripped; `libjingle_peerconnection_so.so` excluded from APK |
| `:devtools` | Debug Overlay | Upstream `DevTools` / `DevToolsOverlay` (inert outside debug unless Developer Mode enabled) |
| `rootfs-builder/` | Native & Guest Build Pipeline | `build_rootfs.sh`, `build_proot_ndk.py`, `verify_elf_and_doc01.py`, `native/proot-patches/`, `overlay/` (`android-shim.cjs`, `policy.json`, `openvibe-opencode-bridge.mjs`, `git-credential-openvibe`, `opt/openvibe-shims/bin/*`, `etc/npmrc`, `etc/pip-openvibe-pure-allowlist.txt`) |
| `.github/workflows/` | CI & Signed Release Pipelines | `ci.yml` (policy, tests, lint, rootfs cache, APK + 16-KB ELF gate), `release.yml` (tag/dispatch only, signed APKs + ECDSA P-256 `manifest.json.sig` + CycloneDX 1.5 SBOM + `SHA256SUMS.txt`) |

---

## 5. Two-Zone Security Model & Hardening Architecture

### 5.1 Honest Threat Model
- **Zone 1 (Android Host)** holds all long-lived credentials, Keystore keys, Room DB, DataStore, and proxy servers.
- **Zone 2 (PRoot Guest)** executes Node.js, OpenCode, and agent shell tools. Because PRoot runs under the **same Android UID** as Zone 1 (unrooted Android does not grant user namespaces or `CLONE_NEWNET`), PRoot is **defense-in-depth** against accidental secret leakage, prompt injection, and hostile repo configs (`OPENCODE_DISABLE_PROJECT_CONFIG=1`, `"plugins": []`, `"mcp": {}`) — **not** an unbreakable kernel sandbox against a native zero-day exploit.
- **Never claim or design around false kernel isolation.** Instead, enforce every defense-in-depth boundary strictly:
  1. **Zero raw secrets in Zone 2:** Raw BYOK keys, Git PATs, SSH private keys, and remote chamber passwords stay exclusively inside `EncryptedCredentialsVault` (Zone 1).
  2. **Zero secrets in PRoot `argv` or host env:** `OpenChamberLaunchSpecBuilder` clears `hostEnv`, keeps `PROOT_WITH_LIBANDROID_SHMEM` unset, omits `OPENCODE_CONFIG_CONTENT` from argv (OpenCode reads read-only `/run/openvibe-config/opencode.json`), and writes `OPENCHAMBER_UI_PASSWORD` to a `0400` `O_NOFOLLOW` file read by `/bin/sh -c` before `exec`.
  3. **Read-only `/run/openvibe-config` (`-EROFS`):** Enforced by PRoot Patch B (`rootfs-builder/native/proot-patches/0002-erofs-ro-config-guard.patch`) using canonical `OPENVIBE_RO_CONFIG_HOST_DIR`.
  4. **Guest-writable I/O protection (`SafeGuestFileIo`):** Because `/root` (`guest_home`) is guest-writable, host code reading/writing `.gitconfig` or config files MUST use `O_NOFOLLOW | O_NONBLOCK`, verify `S_ISREG` via `Os.fstat`, check bounded ancestor symlinks, create temp files with `O_CREAT | O_EXCL | O_NOFOLLOW`, call `Os.fchmod(fd)` + `fd.sync()` **before** `Os.rename`, cap read size (`256 KiB`), and sanitize INI values against `\r`, `\n`, `\u0000`, `[`, `]`, `\`, `"`, `;`, `#`.
  5. **Least-privilege workspace bind mounts (`DirectPhoneStorageManager`):** Bind-mount **only** the selected canonical project directory (never the whole `/storage/emulated/0` unless the user explicitly chooses root); reject `/`, `/data`, `/system`, `/proc`, `/sys`, `/dev`, `/vendor`, `/odm`, `/product`, `/apex`, `/storage/<vol>/Android`, `Android/data`, `Android/obb`, unmounted secondary volumes, `:`/control chars, and symlink escapes.
  6. **Strict WebView Origin & Profile Isolation:**
     - `AllowedOrigin` matches exact `(scheme, canonicalHost, effectivePort)` (RFC 5952 IPv6 canonicalization, trailing-dot stripping, rejects `userInfo`, alternate/octal/hex/decimal IPv4, `0.0.0.0`, `::`, metadata IPs `169.254.169.254` / `169.254.170.2` / `metadata.google.internal`, and OpenVibe's reserved local ports `{4097, 4098, 4099, 4197}`).
     - `WebSessionProfiles` maps remote IDs to collision-free SHA-256 profile names (`openvibe-remote-<16hex>`), sets `isIsolatedMultiProfile = true` **only** if both `setProfile` and `profile.cookieManager` succeed, disables third-party cookies on `local` and fallback, and verifies the `Boolean` return of `deleteProfile()`.
     - `OpenChamberWebView` exposes **no** unrestricted `@JavascriptInterface`: the frozen `window.OpenVibeBridge` exists **only** on the exact local `AllowedOrigin` and `isMainFrame == true` via `WebViewCompat.addWebMessageListener` + `addDocumentStartJavaScript`. `allowFileAccess = false`, `allowContentAccess = false`, `MIXED_CONTENT_NEVER_ALLOW`, `PermissionRequest.deny()`, `onReceivedSslError` calls `handler?.cancel()`, external `ACTION_VIEW` intents require `hasGesture()`, `saveBase64Download` caps at `25 MiB` with rate limiting + atomic `O_CREAT|O_EXCL` unique non-dotfile filenames.
  7. **Strict SSRF & Proxy Hardening:**
     - `CustomEndpointSsrfGuard` validates before save AND inside `OkHttpClient.dns` right before TCP SYN (blocks loopback, link-local/metadata, IPv4-mapped/NAT64 IPv6, multicast/reserved; `allowLanOptIn` relaxes private RFC1918/CGNAT/ULA only and still blocks public plain HTTP!).
     - `HostResilienceInterceptor` checks `x-openvibe-proxy-token` with `MessageDigest.isEqual`, strips cross-provider auth headers, injects `[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]` strictly into system prompt fields before SHA-256 request sealing, caps requests (`32 MiB`) and SSE turns (`16 MiB` / `25,000` frames), performs max `1` pre-header socket reconnect (no Early-200), and persists pre-flush WAL + `< 4 MiB` `undo_staging` backups (excluding `.env*`, `*.pem`, `*.key`, symlinks).
     - `HostCredentialHelperServer` (`broker.sock`) and `SshAgentBridgeServer` (`ssh-agent.sock`) enforce `0700` parent, `0600` socket, `<= 107`-byte `sun_path`, and `SO_PEERCRED` (`peerUid == Process.myUid()`) before reading a single byte.
  8. **4-Gate ECDSA P-256 Updater (`:updater`):** Gate 0 `StatFs` headroom → Gate 1 native JCA `SHA256withECDSA` + anti-rollback + strict 2-mode enum + GitHub Releases URL prefix → Gate 2 constant-time SHA-256 + byte size → Gates 3–4 API 33+ `GET_SIGNING_CERTIFICATES` X.509 signer match.

---

## 6. What You SHOULD Do (Patterns, Conventions & Architecture)

### 6.1 Concurrency, Lock Ordering & Atomic Persistence
- **Always respect `LockOrderTracker`'s 6-level hierarchy** (`LEVEL_0` → `LEVEL_5` strictly increasing; debug/test throws `LockHierarchyViolationException`, release is zero-cost inline):
  - `LEVEL_0_LIFECYCLE_ORCHESTRATION_GATE` (0): `PreUpdateEngineQuiescer`, `LmkdRecoveryCoordinator`
  - `LEVEL_1_ORCHESTRATOR_MUTEX` (1): `updaterQuiesceMutex`, `recoveryMutex`
  - `LEVEL_2_DAEMON_BOOTSTRAP` (2): `EngineLifecycleRepository.lifecycleMutex`, `AssetRootfsVerifyAndExtractor.bootstrapMutex`
  - `LEVEL_3_WORKSPACE_LOCK` (3): `WorkspaceLockCoordinator.lockMutex`
  - `LEVEL_4_SERIAL_IO_LANE` (4): `SyncSerialDispatcher`, `EditorBufferPreTurnGate.bufferFlushMutex`, `ContextSnapshotStore.walWriteMutex`
  - `LEVEL_5_LEAF_STORE` (5): Short Room transactions & `AtomicFilePersistence` 64-stripe rename lock (`fd.sync()` & `fsyncDirectory()` always run *outside* leaf locks on `AtomicIoPool`).
- **Always use `MonotonicClock`** (`elapsedRealtime()`) for timeouts, backoff timers, rate limits, snoozes, and startup deadlines — never `System.currentTimeMillis()` (which jumps on NTP/timezone changes).
- **Always rethrow `CancellationException`** inside broad `catch (t: Throwable)` blocks after cleanup (structured concurrency).
- **Always use `AtomicFilePersistence`** for Zone-1 host files and **`SafeGuestFileIo`** for files inside guest-writable directories (`/root`, `guest_home`).

### 6.2 Foreground Service, Background Lifecycle & Thermal Hygiene
- `EngineForegroundService` runs with `foregroundServiceType="specialUse"` (using `@RequiresApi(34)` helper on API 34+ and 2-arg `startForeground` on API 33), `stopWithTask="false"`, and `ServiceCompat.stopForeground`.
- Keep `wakeLock` and `wifiLock` guarded by `lockGuard` and release them cleanly on stop/destroy.
- Background 5-minute idle auto-stop relies on BOTH `EngineControlBridge.isAppInForeground` (driven by `AppPhases`) AND `EngineControlBridge.isTurnActiveProvider` (wired to `HostResilienceInterceptor.hasActiveInFlightCalls()`). Never disable `isTurnActiveProvider` or hardcode `isAppInForeground = true` — doing so either leaks the FGS forever or kills active agent turns mid-flight.
- Keep `ThermalMonitorRepository` wired through `ThermalMitigationRegistry` (`StateFlow`); respect `throttleTerminalFps`, `pauseBackgroundInboundSafSync`, `trimUiImageAndDiffCaches`, and validated `guestEnvOverrides`.

### 6.3 Jetpack Compose UI, Accessibility (a11y) & Bilingual RTL (`en` + `fa-IR`)
- **Use `OpenCodeTheme.colors` and `OpenCodeTypography`** — never hardcode dark-only hex backgrounds that break light mode, and ensure **WCAG AA contrast (`>= 4.5:1`)** for all normal text (e.g., warning CTA uses `#A64B12` with white text).
- **Minimum `48.dp` interactive touch targets** everywhere (`.heightIn(min = 48.dp)` / `.minimumInteractiveComponentSize()`), including top bars, pills, dialog buttons, and overlay actions.
- **Semantic accessibility on every interactive element:** `semantics { heading() }` on screen/section headers, `Role.Button`, `stateDescription` (`Active`, progress %), `LiveRegionMode.Polite` on status headers/notices/loading overlays, full-row `Modifier.toggleable(role = Role.Switch / Role.Checkbox)` on switches/checkboxes, `contentDescription` on progress indicators and icon buttons.
- **Large font scale (1.5×–2.0×) & narrow screens:** Use `Modifier.weight(1f)` on header titles beside badges/buttons, `FlowRow` for multi-button action bars, `verticalScroll` on error/waiting cards, and concise field labels with `supportingText`.
- **Reduced motion:** Check `ValueAnimator.areAnimatorsEnabled()` when adding `AnimatedContent` or screen transitions.
- **Full `en` + `fa-IR` localization:** Put **every** user-facing string in BOTH `android/app/src/main/res/values/strings.xml` and `android/app/src/main/res/values-fa/strings.xml` (using positional format args `%1$s`, `%2$d`, zero missing keys). Never hardcode English strings or ASCII arrows (`->`; use `SFSymbol` / `Icons.AutoMirrored`).
- **Strict Bidi / RTL isolation:** Let `Vazirmatn` render Persian prose naturally, and wrap **only technical substrings** (paths, URLs, hostnames, ports, model IDs, code, terminal) in `LtrCodeSubtree` (`LayoutDirection.Ltr` + `JetBrains Mono`). Never wrap localized labels like `"Remote: "` inside `LtrCodeSubtree`.
- **Haptics:** ALWAYS use `remember { dependency(HapticsClient) }.play(Haptic.lightTap)` (or `HapticEffect`).
- **Destructive actions:** Always confirm via `OpenCodeAlertDialog` (Repair Runtime, Delete Remote Chamber, Remove Saved API Key, Remove Git PAT).
- **Clipboard safety:** Cap copied logs/text (`<= 128 KiB` UTF-8) and wrap `ClipboardManager.setPrimaryClip` in `runCatching` to avoid `TransactionTooLargeException`.
- **Long-running operations:** Put coroutine ownership for downloads, installs, and engine operations in application-scoped coordinators (`UpdaterCoordinator`, `OpenVibeEngineCoordinator`), never inside transient composable `rememberCoroutineScope()`s that cancel when a bottom sheet dismisses.

### 6.4 WebView & Pooling Rules
- Hold pooled WebViews in `OpenChamberWebViewPool` with `MutableContextWrapper(context.applicationContext)` — **never** pin an `Activity` reference in a singleton/pool.
- Call `WebSessionProfiles.applyToWebView()` **before** `addWebMessageListener`, `addDocumentStartJavaScript`, or any navigation.
- Always confine `OpenChamberWebViewPool` mutations (`evict`, `evictInactive`, `destroyAll`) to the main thread (`runOnMain`).
- Always post UI callbacks from background threads via `Handler(Looper.getMainLooper())` (not `View.post`), check `!isDestroyed`, and clear callbacks in `destroy()`.
- Pause/resume pooled WebViews with `LifecycleOwner` (`ON_PAUSE` / `ON_RESUME`) and clear `pendingFileCallback?.onReceiveValue(null)` in `DisposableEffect(target.id)` when switching targets or leaving `WebScreen`.
- In `OpenVibeControlRoomShell`, gate remote credential loading via a keyed sealed state (`PasswordLoadState.Loading` vs `Ready(targetId, password)`) so switching between remote chambers can **never** leak Chamber A's password to Chamber B.

### 6.5 Upstream `ai.opencode.*` Code Conventions
When editing inherited upstream modules (`:core` `ai.opencode.*`, `:server`, `:feature:*`, `:devtools`):
- Follow the TCA `Store`/`Reducer`/`Effect` pattern (`android/AGENTS.md` is a helpful style guide for this layer).
- Prefer `AppLog` over raw `android.util.Log`.
- Never violate `TestIsolationRule` or `TestNetworkBlock` in unit tests (zero unmocked external network calls, zero leaked global state).
- Never leak `ai.openvibe.*` dependencies back into upstream pure-protocol layers unless explicitly required (`AfUnixBridgeSocketFactory` in `:server` is an intentional, minimal hook).

---

## 7. What You MUST NOT Do (Hard Rules & Auto-Fail Regressions)

Breaking any item below is a **merge blocker** and/or triggers an automated CI failure:

- **DO NOT** use `Ed25519` in Android JCA (`Signature.getInstance("Ed25519")` / `KeyFactory.getInstance("Ed25519")`). Use native JCA **ECDSA P-256** (`SHA256withECDSA` / `KeyFactory.getInstance("EC")`).
- **DO NOT** pin `objects.githubusercontent.com` in `:updater` (pin only `https://github.com/ManiTheFerfri/OpenVibe/releases/download/` and allow CDN redirects).
- **DO NOT** execute raw SQL `INSERT`/`UPDATE`/`DELETE` writes against `opencode.db` (`SRV-06`). Inspect read-only and settle orphans via `POST /api/session/{sessionID}/synthetic`.
- **DO NOT** return Early-200 HTTP responses before upstream headers arrive, or add competing multi-stage host-side HTTP retry loops duplicating OpenCode's internal retry engine (`SRV-10`).
- **DO NOT** use legacy OpenCode tool names (`"bash"`, `"task"`). Use canonical V2 names (`"shell"`, `"subagent"`).
- **DO NOT** shrink `POST_SWAP_DEEP_SMOKE_TIMEOUT_MS` below `30_000L` ms or treat `HTTP 503` during DB migration as fatal.
- **DO NOT** reference `/opt/opencode/bin/bun` or `opencode serve --service`.
- **DO NOT** set `PROOT_WITH_LIBANDROID_SHMEM` to any value (not even `false` or `0`) — it MUST remain **unset**.
- **DO NOT** add `firebaseMessaging`, FCM services, or Play Services messaging dependencies.
- **DO NOT** use `DocumentFile` in `:workspace`.
- **DO NOT** use `LD_PRELOAD` or read `/proc/net/tcp` / `/proc/net/tcp6` in `:engine`, `:server`, or `:resilience`.
- **DO NOT** re-enable or expose `RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, `FOREGROUND_SERVICE_MICROPHONE`, `ACCESS_LOCAL_NETWORK`, `android.hardware.microphone`, `VoiceCallService`, `DictationRecordingService`, `StartCallTileService`, `BackgroundCallActivity`, `libjingle_peerconnection_so.so`, or any visible mic/voice UI.
- **DO NOT** add `LeftToRight` configuration overrides to `MainActivity`, `ShareActivity`, or `AskOpenCodeActivity`.
- **DO NOT** leave any `@DeclaredStub` annotation in `src/main/{kotlin,java}` across any module in `android/settings.gradle.kts` (`CI-STUB-01`).
- **DO NOT** call `Vibrator`, `VibrationEffect`, `performHapticFeedback`, `LocalHapticFeedback`, or `HapticFeedbackConstants` directly in `src/main/` (`HapticsAuditTests` will fail CI).
- **DO NOT** weaken `network_security_config.xml` to permit global cleartext HTTP, or trust user certificates outside `<debug-overrides>`.
- **DO NOT** attach `@JavascriptInterface` globally to `OpenChamberWebView` or expose `OpenVibeBridge` to remote chambers or `*.cloudflareaccess.com`.
- **DO NOT** pass raw secrets (`OPENCHAMBER_UI_PASSWORD`, `OPENCODE_CONFIG_CONTENT`, API keys, PATs) on PRoot command-line argv, in logs, or in Compose UI state.
- **DO NOT** bind-mount the entire `/storage/emulated/0` by default (only when the user explicitly selects the storage root, matching Section 5.1) or allow `/storage/<vol>/Android`, `Android/data`, `Android/obb`, `/data`, `/system` in `DirectPhoneStorageManager`.
- **DO NOT** interpolate `${{ ... }}` directly inside `run:` shell/Python blocks in `.github/workflows/*.yml`, export signing secrets into `$GITHUB_ENV`, use unpinned mutable GitHub Action tags (`@v4` without 40-char SHA), or re-add `push.branches: [main]` to `release.yml`.
- **DO NOT** commit `*.tar.zst`, `*.apk`, `*.keystore`, `*.jks`, `.env*`, or `local.properties` into Git.
- **DO NOT** weaken or mock away the system under test in unit/instrumentation tests just to make CI green.

---

## 8. Hard-Won Platform, Android & Testing Gotchas

Every item below was discovered empirically on real Android 13/15 devices, Windows/Linux hosts, and CI:

- **`HapticsAuditTests` only triggers on POSIX paths (`"/src/main/" in it.path`):** On Windows hosts, `HapticsAuditTests` can appear to pass because paths use `\`, then fail on Linux CI. Always use `HapticsClient` and check for `LocalHapticFeedback`/`performHapticFeedback` before pushing.
- **Robolectric SunJCE & Bundled SQLite `ClassLoader` Collisions:** Loading `sqliteJni` or SunJCE `Cipher`/`KeyGenerator` across both plain JUnit (`AppClassLoader`) and Robolectric (`SandboxClassLoader`) in the same worker throws `SecurityException: Framework jar verification can not be initialized` or `UnsatisfiedLinkError`. Keep `forkEvery = 1` on `tasks.withType<Test>()` in modules that mix them (`:app`, `:core`, `:feature:settings`, `:recovery`, `:updater`), run real JCA AES-GCM tests in plain JUnit4, use a pure-Kotlin `VaultCipherBackend` in Robolectric Room tests, and verify real `AndroidKeyStoreCipherBackend` in `androidTest`.
- **Windows Host Test Quirks (Linux CI Is Authoritative):**
  - AndroidX DataStore `File.renameTo` fails to overwrite `.preferences_pb` on Windows NTFS — use an in-memory `DataStore<Preferences>` in host JVM tests that mutate prefs repeatedly, and verify real `PreferenceDataStoreFactory` on Android/AVD.
  - Upstream `:core` `TraceTests.kt` can fail on Windows NTFS path/file locking outside `ai.openvibe.*`.
  - `DirectPhoneStorageManagerTests` and some `OpenChamberServerManagerTests` assert POSIX `/` paths and reject `:` in bind paths (so Windows `C:\` temp dirs trigger the colon guard). Run full suite on Linux/WSL/CI for authoritative results.
- **Robolectric `StructStat` Zero Stub:** Under Robolectric, `Os.fstat(fd)` returns a stubbed `StructStat` with `st_mode == 0`. `SafeGuestFileIo` intentionally distinguishes `st_mode == 0` (stub only) from real `ErrnoException`s (which fail closed). Always verify `O_NOFOLLOW | O_NONBLOCK` + `S_ISREG` + `fchmod` on a live Android AVD too.
- **Pooled `WebView` Detached `View.post` Trap:** Calling `View.post { ... }` on an `OpenChamberWebView` while detached from a window silently stalls/drops callbacks until re-attached. Always dispatch through `Handler(Looper.getMainLooper())` with `!isDestroyed` checks.
- **`WebViewCompat.setProfile` Must Run First:** Calling `setProfile` after `addWebMessageListener` or `addDocumentStartJavaScript` can fail or desync cookies. Keep `onConfigureProfile` at the very start of `OpenChamberWebView` construction.
- **Node.js `os.networkInterfaces()` SELinux `EACCES`:** Android SELinux blocks netlink interface enumeration in guest Node.js. `NODE_OPTIONS=--require /opt/openvibe/android-shim.cjs` intercepts strictly netlink permission errors (`EACCES`, `EPERM`, `ENOTSUP`, `EAFNOSUPPORT`, `EOPNOTSUPP`, including inside `ERR_SYSTEM_ERROR.info.code`) and returns `{ lo: [127.0.0.1, ::1] }` while rethrowing unrelated errors (`ENOMEM`, `EINVAL`, `TypeError`).
- **POSIX `AF_UNIX sun_path` 108-Byte Limit:** Host paths to `opencode.sock`, `broker.sock`, and `ssh-agent.sock` MUST stay `<= 107` bytes. Keep AVD instrumentation test directories short (e.g., `<filesDir>/m7`, `<filesDir>/m24`).
- **Uncheckpointed WAL `opencode.db` After `SIGKILL`:** Plain `SQLITE_OPEN_READONLY` cannot recover an uncheckpointed `-wal`/`-shm` file. `OpenCodeSqliteSessionInspector` copies `{opencode.db, -wal, -shm}` to an isolated temp scratch dir to replay WAL and run `PRAGMA quick_check;` while touching **0 bytes** of real `opencode.db`.
- **Library `androidTest` Cleartext for Loopback `MockWebServer`:** Library test APKs (`:resilience`, `:recovery`, `:updater`) do not inherit `:app`'s `network_security_config.xml`. Place `android:usesCleartextTraffic="true"` strictly in `src/androidTest/AndroidManifest.xml`, never `src/main/`.
- **`:app` Instrumentation Package Suffix & `adb install` Checks:** The `emulatorDevDebug` test runner is `ai.openvibe.android.debug.test/androidx.test.runner.AndroidJUnitRunner` (note `.debug`). Always check the exit code of `adb install -r -t` so an `adb` glitch never leaves a stale APK installed.
- **PRoot Rootfs `/dev/*` Nodes:** `build_rootfs.sh` strips `/dev/*`, `/proc/*`, and `/sys/*` inside the staging directory before packing so unprivileged tar extraction never needs `CAP_MKNOD` (PRoot bind-mounts host `/dev` at runtime).
- **Low-RAM (16 GB) Host Gradle + Emulator Discipline:** Stop Gradle daemons (`./gradlew --stop`) before booting an AVD, never run two AVDs simultaneously, and pass `--no-parallel --max-workers=1 --console=plain` whenever a Gradle build runs alongside an emulator.
- **Gradle Configuration Cache & Offline Robolectric SDKs:** `android/gradle.properties` enables `org.gradle.configuration-cache=true`. Keep custom Gradle tasks (`Verify16KbElfAlignmentTask`, `Extract*HostSqliteNativesTask`, `verifyNoDeclaredStubs`) configuration-cache-safe. Robolectric offline SDKs are staged automatically by `prepareRobolectricSdks` in `android/build.gradle.kts`.

---

## 9. Build, Test & Verification Playbook (Commands & Stop Conditions)

### 9.1 Copy-Pasteable Verification Commands (Unit vs. Emulator/Device)

**Tier 1 — Host JVM Unit Tests, Stub & Lint Gate** *(exact `.github/workflows/ci.yml` gate; runs without rootfs `.tar.zst` or emulator)*:
```bash
cd android
./gradlew \
  :verifyNoDeclaredStubs \
  :core:testDebugUnitTest \
  :server:testDebugUnitTest \
  :devtools:testDebugUnitTest \
  :workspace:testDebugUnitTest \
  :engine:testDebugUnitTest \
  :resilience:testDebugUnitTest \
  :recovery:testDebugUnitTest \
  :updater:testDebugUnitTest \
  :app:testEmulatorDevDebugUnitTest \
  :app:lintEmulatorDevDebug \
  :app:lintArm64Release \
  --no-parallel --max-workers=2 --console=plain
```

**Tier 1B — Fast Targeted Module Checks & `:feature:*` Suites** *(during iteration or whenever editing `:feature:*`)*:
```bash
cd android
./gradlew :app:testEmulatorDevDebugUnitTest --tests "ai.openvibe.android.web.*" --console=plain
./gradlew :feature:settings:testDebugUnitTest :feature:settings:lintDebug --console=plain
# Replace :feature:settings with any touched :feature:{system,media,composer,transcript,drawer,session}
```

**Tier 2 — Script, Workflow, Haptics & Localization Parity Checks** *(host-only, seconds; run in **Linux / WSL / Git Bash** — POSIX shell syntax for `bash -n` and `<<'PY'` heredocs)*:
```bash
# Shell, JS shim, Python verifier syntax
bash -n rootfs-builder/build_rootfs.sh
node --check rootfs-builder/overlay/opt/openvibe/android-shim.cjs
python3 -m py_compile rootfs-builder/verify_elf_and_doc01.py

# Workflow YAML syntax + verify zero `${{ ... }}` inside `run:` blocks
python3 - <<'PY'
import glob, yaml
for path in sorted(glob.glob(".github/workflows/*.yml")):
    doc = yaml.safe_load(open(path, encoding="utf-8"))
    for jname, job in (doc.get("jobs") or {}).items():
        for step in (job.get("steps") or []):
            run = step.get("run", "")
            assert "${{" not in run, f"Unsafe expression in {path} job {jname}: {step.get('name')}"
print("WORKFLOWS OK")
PY

# Verify en & fa string keys, positional format specifiers (incl. flags/width/precision), and zero bare %s/%d
python3 - <<'PY'
import re, xml.etree.ElementTree as ET
# Matches %% (consumed as literal pair) or any printf-style placeholder (no space flag, avoiding "50% done" false positives)
any_fmt = re.compile(r"%%|%([0-9]+\$)?[-+#0,(]*[0-9]*(?:\.[0-9]+)?[a-zA-Z%]")
pos_fmt = re.compile(r"^[0-9]+\$[-+#0,(]*[0-9]*(?:\.[0-9]+)?[a-zA-Z]$")
def load(p):
    return {
        e.attrib["name"]: ((e.text or ""), e.attrib.get("formatted") != "false")
        for e in ET.parse(p).getroot().findall("string")
    }
def check_placeholders(val):
    tokens = []
    for m in any_fmt.finditer(val):
        raw = m.group(0)
        if raw == "%%":
            continue
        spec = raw[1:]  # strip leading %
        if not pos_fmt.match(spec):
            return None, raw
        tokens.append(spec)
    return sorted(tokens), None
en = load("android/app/src/main/res/values/strings.xml")
fa = load("android/app/src/main/res/values-fa/strings.xml")
ov_en = {k: v for k, v in en.items() if k.startswith("openvibe_")}
missing = sorted(set(ov_en) - set(fa))
bad_pos, bad_fmt = [], []
for k, (en_val, en_fmt) in ov_en.items():
    if not en_fmt:
        continue
    en_toks, en_bad = check_placeholders(en_val)
    if en_bad:
        bad_pos.append((k, "en", en_bad))
        continue
    if k in fa:
        fa_val, fa_fmt = fa[k]
        if not fa_fmt:
            continue
        fa_toks, fa_bad = check_placeholders(fa_val)
        if fa_bad:
            bad_pos.append((k, "fa", fa_bad))
        elif en_toks != fa_toks:
            bad_fmt.append((k, en_toks, fa_toks))
assert not missing and not bad_pos and not bad_fmt, f"missing={missing} bad_pos={bad_pos} bad_fmt={bad_fmt}"
print(f"LOCALIZATION OK ({len(ov_en)} openvibe_* keys)")
PY
```

**Tier 3 — Instrumentation APK Compile + Release APK & 16-KB ELF Gate** *(ELF/release assembly requires `rootfs-*.tar.zst` from Section 10)*:
```bash
cd android
# Compile instrumentation APKs (CI gate)
./gradlew \
  :core:assembleDebugAndroidTest \
  :workspace:assembleDebugAndroidTest \
  :engine:assembleDebugAndroidTest \
  :app:assembleEmulatorDevDebugAndroidTest \
  --no-parallel --max-workers=2 --console=plain

# Build release/dev APKs + 16-KB ELF & DOC-01 gate
./gradlew \
  :verifyNoDeclaredStubs \
  :app:assembleArm64Release \
  :app:assembleEmulatorDevDebug \
  :app:assembleEmulatorDevRelease \
  :app:verify16KbElfAlignment \
  --no-parallel --max-workers=2 --console=plain
```

**Tier 4 — Live Android Emulator / Device `androidTest` (`x86_64` AVD API 33 & API 35, or `arm64-v8a` device)**:
*Host JVM / Robolectric tests CANNOT prove Chromium `MULTI_PROFILE`/`WebMessageListener`, real Linux `O_NOFOLLOW|O_NONBLOCK`/`fchmod`, hardware `AndroidKeyStore`, API 33 `BundledSQLiteDriver`, `specialUse` FGS startup, or live PRoot execution.*
```bash
# 1. Stop Gradle daemons before booting AVD on 16 GB hosts
cd android && ./gradlew --stop && cd ..

# 2. Install APKs (ALWAYS verify exit code == 0)
adb install -r -t android/app/build/outputs/apk/emulatorDev/debug/app-emulatorDev-debug.apk
adb install -r -t android/app/build/outputs/apk/androidTest/emulatorDev/debug/app-emulatorDev-debug-androidTest.apk

# 3. Run core :app instrumentation suites
adb shell am instrument -w -e class ai.opencode.app.OpenVibeM01LaunchTest \
  ai.openvibe.android.debug.test/androidx.test.runner.AndroidJUnitRunner

adb shell am instrument -w -e class ai.openvibe.android.app.M24OpenChamberIntegrationInstrumentedTest \
  ai.openvibe.android.debug.test/androidx.test.runner.AndroidJUnitRunner

adb shell am instrument -w -e class ai.openvibe.android.app.M17AdaptiveUiAndRtlInstrumentedTest \
  ai.openvibe.android.debug.test/androidx.test.runner.AndroidJUnitRunner

adb shell am instrument -w -e class ai.openvibe.android.app.M22RealAgentLoopInstrumentedTest \
  ai.openvibe.android.debug.test/androidx.test.runner.AndroidJUnitRunner

# 4. Run library module suites as needed (discover runner with: adb shell pm list instrumentation)
adb install -r -t android/engine/build/outputs/apk/androidTest/debug/engine-debug-androidTest.apk
adb shell am instrument -w -e class ai.openvibe.android.engine.M08ForegroundServiceInstrumentedTest \
  ai.openvibe.android.engine.test/androidx.test.runner.AndroidJUnitRunner

# 5. Cold-start crash check
adb logcat -d -s AndroidRuntime:E
```

### 9.2 "Don't Touch X Without Y" Verification Gates

| If you touch (`X`) | Mandatory verification gate (`Y`) | Unit tests enough? |
|---|---|---|
| `OpenChamberWebView*`, `WebSession*`, `WebScreen`, `OpenVibeControlRoomShell` | Tier 1 + live AVD **`M24OpenChamberIntegrationInstrumentedTest`** (proves `WebMessageListener` local bridge, cross-origin isolation, `MULTI_PROFILE`, file-download sanitization) | **NO — Emulator/Device required** |
| `OpenChamberServerManager`, `OpenChamberLaunchSpecBuilder`, `SafeGuestFileIo`, `ProotSeccompSelfTester`, `AssetRootfsVerifyAndExtractor` | Tier 1 + live AVD **`M05RealRootfsInstrumentedTest`** & **`M24OpenChamberIntegrationInstrumentedTest`** (API 33 + API 35 for syscall/seccomp/`O_NOFOLLOW`) | **NO — Emulator/Device required** |
| `EncryptedCredentialsVault`, `OpenVibeCoreDatabase`, `StorageRetentionPruner`, `RemoteChamberStore` | Tier 1 + live AVD **`M02CoreInstrumentedTest`** & **`M03DatabaseInstrumentedTest`** (API 33 + API 35 for real Keystore & `BundledSQLiteDriver`) | **NO — Emulator/Device required** |
| `EngineForegroundService`, `EngineLifecycleRepository`, `TelemetryNotificationController` | Tier 1 + live AVD **`M08ForegroundServiceInstrumentedTest`** (API 33 + API 35 for 2-arg vs `specialUse` FGS) | **NO — Emulator/Device required** |
| `:updater`, `UpdaterCoordinator`, `PostUpdateMigrationOrchestrator` | Tier 1 + live AVD **`M16UpdaterInstrumentedTest`** (API 33 + API 35 for Conscrypt ECDSA P-256 & journaled swap) | **NO — Emulator/Device required** |
| `:recovery` (`OpenCodeSqliteSessionInspector`, `LmkdRecoveryCoordinator`) | Tier 1 + live AVD **`M13RecoveryModuleInstrumentedTest`** & **`M13RealProotRecoveryInstrumentedTest`** | **NO — Emulator/Device required** |
| `HostResilienceInterceptor`, `HostGitHttpProxy`, `HostCredentialHelperServer`, `SshAgentBridgeServer`, `ThermalMonitorRepository` | Tier 1 + live AVD **`M06ResilienceInstrumentedTest`** / **`M14ThermalMonitorInstrumentedTest`** / **`M15GitSshBrokerInstrumentedTest`** / **`M15RealProotGitBrokerInstrumentedTest`** | **NO — Emulator/Device required** |
| `DirectPhoneStorageManager`, `:workspace` lock/SAF sync | Tier 1 (on Linux/CI — Windows `C:\` hits colon guard) + live AVD **`M09`/`M10`/`M11`** if touching lock/SAF sync | **Emulator required for SAF/symlink/lock** |
| `AndroidManifest.xml`, `VoiceAvailability`, `network_security_config.xml`, `data_extraction_rules.xml` | Tier 1 (`OpenVibeM01ComplianceTests`) + inspect merged `arm64Release` manifest + live AVD **`OpenVibeM01LaunchTest`** | **NO — Merged manifest + AVD required** |
| `values/strings.xml`, `HomeScreen`, `WebScreen`, `SettingsScreen` | Tier 1 + update **`values-fa/strings.xml`** + Tier 2 localization parity script + `M17AdaptiveUiAndRtlInstrumentedTest` (RTL/a11y) | **AVD recommended for RTL/a11y** |
| Any `:feature:*` module | Tier 1 + `:feature:<name>:testDebugUnitTest :feature:<name>:lintDebug` + `HapticsAuditTests` | Yes (plus AVD for UI/WebView changes) |
| `rootfs-builder/*` or `android/app/src/*/assets/runtime/*.meta` | See **Section 10** (rebuild both ABIs + `:app:verify16KbElfAlignment` + API 33/35 AVD E2E) | **NO — Full rootfs + ELF + AVD required** |
| `.github/workflows/*.yml` | Tier 2 YAML + `${{` check + verify immutable 40-char action SHAs (see **Section 11**) | Host script check |

### 9.3 Explicit Agent Stop Conditions
**STOP immediately and report the exact blocker** (never bypass, mock away, or weaken checks) if any of these occur:
1. **`CI-STUB-01` (`:verifyNoDeclaredStubs`) fails** — remove the stub or finish the implementation; never exclude a file from the task.
2. **`HapticsAuditTests` fails** — refactor to `HapticsClient`; never add exclusions.
3. **`OpenVibeM01ComplianceTests` fails** — voice/FCM/LAN/RTL leaked back into manifest or reducers; fix the leak.
4. **`:app:verify16KbElfAlignment` fails** — fix ELF alignment, `DT_NEEDED`, LSE instructions, shim set, or `.meta` mismatch; never relax `verify_elf_and_doc01.py`.
5. **A Tier 4 (`androidTest`) gate is required by Section 9.2, but no emulator/device is available** — report clearly which instrumentation tests are unverified (`[REQUIRES-EMULATOR-TEST]` / `[REQUIRES-DEVICE-TEST]`) instead of claiming full verification.
6. **An upstream tarball SHA-256 or ECDSA P-256 signature verification fails** — stop and investigate supply-chain integrity; never disable verification.

### 9.4 Toolchain & Environment Pointers
- **JDK & Android SDK/NDK versions:** Defined in `android/build-logic/src/main/kotlin/OpenCodePlugins.kt` (`jvmToolchain`, `MIN_SDK`, `COMPILE_SDK`, `TARGET_SDK`, `buildToolsVersion`) and `.github/workflows/ci.yml` (`NDK` version and installed `sdkmanager` packages).
- **Library versions:** Defined in `android/gradle/libs.versions.toml`.
- **Rootfs build host tools (Linux / WSL 2 only, only when touching `rootfs-builder/`):** `mmdebstrap`, `qemu-user-static`, `binfmt-support`, `zstd`, `xz-utils`, `curl`, `python3`, `llvm-strip`/`binutils`, `node`.

---

## 10. Rootfs Builder, PRoot NDK & 16-KB ELF Gates

### 10.1 Copy-Pasteable Rootfs, PRoot & ELF Verification Commands
```bash
# 1. Syntax checks before building
bash -n rootfs-builder/build_rootfs.sh
node --check rootfs-builder/overlay/opt/openvibe/android-shim.cjs
python3 -m py_compile rootfs-builder/verify_elf_and_doc01.py

# 2. Rebuild BOTH ABIs + tracked .meta + .packages sidecars (Linux / WSL 2)
./rootfs-builder/build_rootfs.sh all
# (Or single ABI during iteration: ./rootfs-builder/build_rootfs.sh arm64-v8a | x86_64)

# 3. Rebuild libproot.so & libproot_loader.so (ONLY if touching native/proot-patches/ or build_proot_ndk.py)
python3 rootfs-builder/build_proot_ndk.py

# 4. Run full APK assembly + 16-KB ELF + DOC-01 + shim + .meta verification gate
cd android
./gradlew :verifyNoDeclaredStubs :app:assembleArm64Release :app:assembleEmulatorDevDebug :app:assembleEmulatorDevRelease :app:verify16KbElfAlignment --no-parallel --max-workers=2 --console=plain
```
Expected gate markers: `CI-STUB-01 PASSED` and `[M04 GATE PASSED]` (checks every `.so` in all built APKs and every `arm64-v8a` guest ELF for `p_align >= 0x4000 && p_align % 0x4000 == 0`, `libproot.so` `DT_NEEDED ⊆ {libc.so, libdl.so}`, zero ARMv8.1 LSE instructions, exact shim inventory in `rootfs-builder/overlay/opt/openvibe-shims/bin/`, zero compilers, `/etc/opencode` absent, `.meta` SHA-256 & `@openchamber/web` version match, and `[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]`).

### 10.2 "Don't Touch X Without Y" Rootfs & Native Gates
- **Don't touch `rootfs-builder/build_rootfs.sh` or `rootfs-builder/overlay/` without:**
  1. Rebuilding **both** ABIs (`./rootfs-builder/build_rootfs.sh all`) so `android/app/src/{arm64,emulatorDev}/assets/runtime/rootfs-*.meta` stay in sync with the script.
  2. Running `:app:verify16KbElfAlignment` and `:app:testEmulatorDevDebugUnitTest --tests "ai.opencode.app.OpenVibeM04PipelineTests"`.
  3. Running live AVD `M05RealRootfsInstrumentedTest` + `M24OpenChamberIntegrationInstrumentedTest` (and `M07`/`M22` if touching `opencode` or bridge scripts).
- **Don't touch `rootfs-builder/native/proot-patches/` or `rootfs-builder/build_proot_ndk.py` without:**
  1. Running `python3 rootfs-builder/build_proot_ndk.py` for both `arm64-v8a` and `x86_64`.
  2. Verifying `PROOT_UNBUNDLE_LOADER`, `PROOT_DISABLE_LOADER_32BIT`, `PROOT_WITH_LIBANDROID_SHMEM` **unset**, `-march=armv8-a` (0 LSE), static `libtalloc`, 16-KB alignment, and Patch B (`-EROFS`) via `:app:verify16KbElfAlignment`.
  3. Running live AVD `OpenVibeM04AssetSmokeTest`, `M05RealRootfsInstrumentedTest`, `M07RealDaemonInstrumentedTest`, and `M24OpenChamberIntegrationInstrumentedTest`.
- **Don't bump bundled runtimes (`@openchamber/web`, `opencode`, `node`) in `build_rootfs.sh` without:**
  1. Verifying and pinning real upstream SHA-256 digests in `rootfs-builder/build_rootfs.sh` (never guess hashes or skip verification).
  2. Updating version assertions in `OpenVibeM04PipelineTests.kt` (confirming `verify_elf_and_doc01.py` parses the new version dynamically).
  3. Rebuilding both ABIs + `:app:verify16KbElfAlignment` + live **API 33 AND API 35** E2E (`M05`, `M07`, `M13`, `M22`, `M24`).
  4. Auditing `opencode` release notes for **forward-only SQLite schema migrations** or CPU ISA requirements (e.g., x64 SSE4.2/POPCNT) that could break `PostUpdateMigrationOrchestrator` rollback or emulators.
  5. Updating `THIRD_PARTY_LICENSES.md` and `README.md`.

### 10.3 Size & Determinism Hygiene (`build_rootfs.sh`)
Preserve all existing deterministic & size-reduction guarantees in `build_rootfs.sh`: `SOURCE_DATE_EPOCH`, deterministic `tar` ownership/ordering/PAX headers, `zstd --ultra -22 --long=27 -T1`, stripping `/usr/local/bin/node` with `llvm-strip --strip-unneeded`, pruning `.pyc`/`.pyo`, `var/cache/debconf/*`, `corepack`, `libfff_c.so`, `node_modules` `.d.ts`/`.ts`/`.tsx`/`.md`/`.map` (preserving `@openchamber/sdk/scripts/*.ts` bin entries), symlinking duplicate `rg`/`git` binaries, trimming Perl `.h`/`.pod`/CJK-EBCDIC `Encode` and non-UTF-8/Latin-1 `gconv`, emptying `/dev/*`, `/proc/*`, `/sys/*`, and emitting `.packages` sidecars for the release SBOM.

---

## 11. CI/CD, Versioning, Licensing & Release Gates

### 11.1 Copy-Pasteable Pre-Commit, Version-Bump & Release Commands
*(Run in **Linux / WSL / Git Bash** — commands below use POSIX `grep`, `awk`, `xargs`, and `cut`.)*
```bash
# 1. Check total branch + staged changed lines outside android/gradle.properties (if > 5, version bump is REQUIRED by ci.yml)
git diff --cached --numstat "$(git merge-base origin/main HEAD)" -- . ':!android/gradle.properties' \
  | awk '{a+=$1+$2} END {print "Total branch + staged lines:", a+0}'

# 2. Check current version in android/gradle.properties
grep -E '^OPENVIBE_VERSION_(CODE|NAME)=' android/gradle.properties

# 3. Verify SPDX header on newly added OpenVibe files
git diff --cached --name-only --diff-filter=A | grep -E '(ai/openvibe/|rootfs-builder/)' | xargs -r head -n 2

# 4. Commit with mandatory DCO Signed-off-by trailer
git commit -s -m "<type>(<scope>): <concise summary>"

# 5. Cut a signed release tag (ONLY after CI is green and tag == v<OPENVIBE_VERSION_NAME>)
VER=$(grep '^OPENVIBE_VERSION_NAME=' android/gradle.properties | cut -d= -f2 | tr -d '\r')
git tag "v${VER}" && git push origin "v${VER}"
```

### 11.2 "Don't Touch X Without Y" CI, Versioning & Release Gates
- **Don't commit/push `> 5` changed lines outside `android/gradle.properties` without** incrementing BOTH `OPENVIBE_VERSION_CODE` (`+1`, strictly greater than base) and `OPENVIBE_VERSION_NAME` (patch/minor/major) in `android/gradle.properties` — `.github/workflows/ci.yml` fails otherwise (docs-only commits intentionally skipping CI may use `[skip ci]`). Never reuse or decrement a pushed version.
- **Don't add new OpenVibe source files (`ai.openvibe.*`, `rootfs-builder/`) without** the Apache-2.0 SPDX header (`// SPDX-License-Identifier: Apache-2.0` on line 1 for Kotlin/Java/JS; `# SPDX-License-Identifier: Apache-2.0` on line 2 below shebang for Shell/Python) and `Signed-off-by:` DCO 1.1 commit trailer (`git commit -s`, per `CONTRIBUTING.md`).
- **Don't add or upgrade any third-party library, font, binary, or bundled package without** updating `THIRD_PARTY_LICENSES.md`.
- **Don't touch `.github/workflows/*.yml` without:**
  1. Pinning every GitHub Action to an **immutable 40-char commit SHA** (with version comment).
  2. Keeping least-privilege `permissions:` (`contents: read` top-level; `contents: write` scoped strictly to release publish job).
  3. Passing all dynamic values via step `env:` and quoted heredocs (`<<'PY'`) — **zero `${{ ... }}` inside `run:`**.
  4. Keeping signing secrets step-scoped (never in `$GITHUB_ENV`) with an `if: always()` temp-key cleanup step.
  5. Keeping `release.yml` triggered **only** by `v*` tag pushes or `workflow_dispatch` (never `push.branches: [main]`).
  6. Running the Tier 2 workflow validation script.
- **Don't cut a `v*` release tag without:**
  1. Confirming `v${OPENVIBE_VERSION_NAME}` in `android/gradle.properties` matches the tag verbatim.
  2. Confirming `OpenVibe CI` is green on that commit.
  3. Confirming `OPENVIBE_UPDATE_PUBKEY_B64` in `android/app/build.gradle.kts` matches the release ECDSA P-256 private key (unless explicitly using `workflow_dispatch` with `allow_key_rotation=true`).
- **Trademarks & Security:** Forks redistributed publicly must change app name, icon, `applicationId`, and signing/update keys (`TRADEMARKS.md`). Report security vulnerabilities privately via GitHub Security Advisories (`SECURITY.md`), never public issues.

### 11.3 Pre-PR Checklist for AI Agents
- [ ] Read every modified file in full and traced real runtime callers (Section 3 — no orphaned/dead code).
- [ ] Verified zero violations of Section 7 hard rules (zero raw haptics, `@DeclaredStub`, `Ed25519`, voice/FCM/LAN leaks, secrets in argv/UI/logs).
- [ ] Updated both `values/strings.xml` and `values-fa/strings.xml` for any new user-facing copy (with `LtrCodeSubtree` on technical substrings and `>= 48.dp` touch targets) and ran Tier 2 localization parity check.
- [ ] Ran Section 9.1 **Tier 1** (CI unit tests + `:verifyNoDeclaredStubs` + `lintEmulatorDevDebug` + `lintArm64Release`) with 0 failures / 0 errors.
- [ ] Ran every required **Section 9.2 / Section 10.2** emulator/device, ELF, or workflow gate for the areas touched (or explicitly stopped & flagged `[REQUIRES-EMULATOR-TEST]` / `[REQUIRES-DEVICE-TEST]` per Section 9.3).
- [ ] Bumped `OPENVIBE_VERSION_CODE` and `OPENVIBE_VERSION_NAME` in `android/gradle.properties` if changed lines `> 5` (and updated `THIRD_PARTY_LICENSES.md` if dependencies changed).
- [ ] Added SPDX headers on new OpenVibe files and committed with `git commit -s` (`Signed-off-by:`).
