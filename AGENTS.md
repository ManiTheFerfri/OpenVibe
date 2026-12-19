# AGENTS.md — AI Contributor & Engineering Guide for OpenVibe

> **Purpose:** This file is the authoritative engineering handbook for AI coding agents (Claude Code, Codex, Antigravity, Cursor, Gemini CLI, etc.) and human contributors working on **`ManiTheFerfri/OpenVibe`**. Read this before editing code, running tests, or opening a pull request.
>
> **Precedence rule (`AGENTS.md` vs. `android/AGENTS.md`):**
> - **This root `AGENTS.md` is authoritative for OpenVibe.**
> - `android/AGENTS.md` is retained from the upstream `anomalyco/opencode-mobile` fork (`b95d9d8`) strictly as a style reference when editing inherited `ai.opencode.*` modules (TCA `Store`/`Reducer`, `DependencyValues`, `AppLog`, `OpenCodeTheme`, `TestIsolationRule`, `WireFixture`). Wherever `android/AGENTS.md` conflicts with this file (for example: "no web views as the app shell", `../ios` parity, `scripts/check.sh`, Firebase Messaging, voice features, or `OpenCode_API_36`), **this root `AGENTS.md` always wins**.

---

## Table of Contents

1. [What OpenVibe Is](#1-what-openvibe-is)
2. [How OpenVibe Works (Runtime Architecture & Lifecycle)](#2-how-openvibe-works-runtime-architecture--lifecycle)
3. [Live Production Paths vs. Inherited/Legacy Paths](#3-live-production-paths-vs-inheritedlegacy-paths)
4. [Complete 17-Module & Directory Map](#4-complete-17-module--directory-map)
5. [Two-Zone Security Model & Hardening Architecture](#5-two-zone-security-model--hardening-architecture)
6. [What You SHOULD Do (Patterns, Conventions & Architecture)](#6-what-you-should-do-patterns-conventions--architecture)
7. [What You MUST NOT Do (Hard Rules & Auto-Fail Regressions)](#7-what-you-must-not-do-hard-rules--auto-fail-regressions)
8. [Hard-Won Platform, Android & Testing Gotchas](#8-hard-won-platform-android--testing-gotchas)
9. [Build, Test & Verification Playbook](#9-build-test--verification-playbook)
10. [Rootfs Builder, PRoot NDK & 16-KB ELF Alignment](#10-rootfs-builder-proot-ndk--16-kb-elf-alignment)
11. [CI/CD, Versioning, Licensing & PR Checklist](#11-cicd-versioning-licensing--pr-checklist)

---

## 1. What OpenVibe Is

**OpenVibe** (`ai.openvibe.android`) is a self-contained, offline-capable **Android coding agent workspace** that runs **OpenChamber Mobile** (`@openchamber/web@2.10.2`) and **OpenCode `v2.5.1`** directly on-device inside a hardened **Debian 13 (`trixie`) PRoot** user-space Linux environment — plus optional authenticated connections to **remote OpenChamber workstations**.

Key properties of the product:
- **Zero runtime `npm install` or root required:** The APK bundles `libproot.so` + `libproot_loader.so` (`termux/proot v5.1.107.105` + static `libtalloc 2.4.3`) and a deterministic `rootfs-<abi>.tar.zst` containing Debian 13 (`trixie`), Node.js `v24.24.0` LTS, `@openchamber/web@2.10.2`, `node-pty`, and compiled `opencode v2.5.1` (with embedded Bun `v1.4.5`).
- **Native Android Control Room + Pooled OpenChamber Mobile WebView:** A Jetpack Compose Control Room (`HomeScreen`, `WebScreen`, `SettingsScreen`) manages engine boot, direct phone storage folders, API provider secrets, Git/SSH credential brokering, remote chambers, diagnostics, and autonomous updates, while rendering OpenChamber's `/mobile.html` inside `MULTI_PROFILE`-isolated Android `WebView`s (`OpenChamberWebViewPool`).
- **Direct Phone Storage + Private POSIX Sandbox:** Uses Android All Files Access (`MANAGE_EXTERNAL_STORAGE`) to bind-mount `/storage/emulated/0/OpenVibe/projects` (or any local folder picked via `OpenDocumentTree`, resolved cleanly to its real POSIX path) straight into PRoot with FUSE-safe Git defaults (`fileMode = false`, `symlinks = false`, `createObject = rename`), plus a guest-private `~/projects-private` directory for POSIX/symlink-heavy repositories.
- **Hardened Android Host Control Plane (Zone 1):** Android Keystore AES-256-GCM vault, loopback API resilience & constitution-injection proxy, zero-buffering Git HTTPS proxy, `AF_UNIX` credential/SSH-agent brokers (`SO_PEERCRED`), `specialUse` Foreground Service, thermal hysteresis self-mitigation, LMKD crash forensics, Room `2.8.5` (`BundledSQLiteDriver`) persistence, and ECDSA P-256 self-updating via GitHub Releases.
- **Android 13–17 (`minSdk = 33`, `compileSdk = 37.1`, `targetSdk = 37`), 64-bit only (`arm64-v8a` production, `x86_64` emulator dev), full English (`en`) and Persian RTL (`fa-IR`) localization.**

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
│    ├── OpenVibeCoreDatabase       (Room 2.8.5 + BundledSQLiteDriver, 9 tbls) │
│    ├── OpenVibePreferencesRepository (DataStore, 21 keys)                    │
│    ├── RemoteChamberStore         (encrypted catalog + Vault passwords)      │
│    ├── StorageRetentionPruner     (file-before-row cleanup in /openvibe)     │
│    ├── ThermalMonitorRepository   (Schmitt-trigger thermal self-mitigation)  │
│    ├── WorkspaceLockCoordinator   (synchronous <1ms cold-start lock restore) │
│    └── UpdaterCoordinator + :updater (4-gate ECDSA P-256 GitHub updater)     │
└───────────────────────────────┬──────────────────────────────────────────────┘
                                │  ptrace / AF_UNIX (0600, SO_PEERCRED) /
                                │  127.0.0.1 loopback (constant-time token)
┌───────────────────────────────▼──────────────────────────────────────────────┐
│ ZONE 2 — UNTRUSTED GUEST COMPUTE PLANE (PRoot + Debian 13 trixie)            │
│                                                                              │
│  libproot.so + libproot_loader.so (16-KB ELF aligned, Patch B -EROFS)        │
│    • /run/openvibe-config (READ-ONLY via Patch B):                           │
│        opencode.json (0444), OPENVIBE_RUNTIME_RULES.md, .openchamber-ui-pw   │
│    • /bin/sh -c reads 0400 password file -> exec node @openchamber/web serve │
│        NODE_OPTIONS=--require /opt/openvibe/android-shim.cjs                 │
│        /etc/openchamber/policy.json -> /opt/opencode/bin/opencode (v2.5.1)   │
│    • /opt/openvibe-shims/bin/* (27 exit-126 shims blocking docker/compilers) │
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
   - Authenticates via `WebSessionAuthenticator.authenticateSession()` (`POST /auth/session` with `Origin` header, strict redirect/cookie validation, bounded 4-thread timeout executor), seeds isolated `CookieManager`, and loads `<baseUrl>/mobile.html`.

### 2.3 Canonical App-Private Directory Layout
**CRITICAL:** Do not mix `<filesDir>` and `<filesDir>/openvibe`. All runtime, rootfs, socket, update, and snapshot paths live under **`File(context.filesDir, "openvibe")`**:

```text
<filesDir>/
├── datastore/
│   ├── openvibe_preferences.preferences_pb   # OpenVibePreferencesRepository (21 keys)
│   └── app-storage.preferences_pb            # Upstream storage
├── database/
│   └── openvibe_core.db (+ -wal, -shm)       # Room 2.8.5 (BundledSQLiteDriver, 9 tables)
├── security/
│   ├── openvibe_secrets.bin                  # EncryptedCredentialsVault (0700/0600, AES-256-GCM)
│   └── cred_catalog.json                     # Non-secret Git host + SSH pubkey metadata
└── openvibe/
    ├── rootfs/                               # Active Debian 13 + Node + OpenChamber + OpenCode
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
        ├── opencode_bridge/opencode.sock     # AF_UNIX (legacy/M07/M22 bridge, <=107 B sun_path)
        ├── cred_broker/broker.sock           # AF_UNIX (0600, SO_PEERCRED, NDJSON)
        └── ssh_agent/ssh-agent.sock          # AF_UNIX (0600, SO_PEERCRED, RFC draft-miller)
```

---

## 3. Live Production Paths vs. Inherited/Legacy Paths

OpenVibe originated as a fork of `anomalyco/opencode-mobile` (`b95d9d8`), was built out natively through M01–M22, and then pivoted in `v0.1.2` to **OpenChamber Mobile WebView + Direct Phone Storage + Remote Chambers**. Knowing what is **live** vs. **legacy/shared** prevents wiring new work into unreachable screens:

| Area | **LIVE in Production (`HEAD`)** | **Inherited / Shared / Legacy (Do NOT Wire New App Features Here)** |
|---|---|---|
| **App UI Shell** | `OpenVibeControlRoomShell.kt` → `HomeScreen.kt`, `WebScreen.kt`, `SettingsScreen.kt` (in `:app`, `ai.openvibe.android.ui`) | `OpenVibeRootNavHost.kt`, `AdaptiveWorkspaceScaffold.kt`, upstream `SettingsView.kt`, `HomeView.kt`, `SessionView*.kt`, `:feature:drawer`/`session`/`transcript`/`composer`/`media` native screens (still compiled & unit-tested; keep green!) |
| **Runtime Coordinator** | `OpenVibeEngineCoordinator.kt` + `OpenChamberServerManager.kt` + `OpenChamberLaunchSpecBuilder.kt` | `EmbeddedEngineRuntimeController.kt` (legacy M07–M22 bridge controller; test-only in `EmbeddedEngineRuntimeControllerTests.kt`), `ProcessTreeSupervisor.kt`, `ProotCommandSpecificationBuilder.kt` (tested in M07/M13/M22) |
| **Workspace Storage** | `DirectPhoneStorageManager.kt` (`MANAGE_EXTERNAL_STORAGE` + POSIX `OpenDocumentTree` resolver) | `SafProjectRegistry.kt`, `FastDocumentsTreeScanner.kt`, `SafBidirectionalSyncEngine.kt`, `InternalWorkspaceFileObserver.kt` (SAF mirror primitives; kept tested and intact) |
| **Updater UI** | `UpdaterCoordinator.kt` (`:app`) + `AutonomousUpdateBottomSheet.kt` (`:feature:settings`) + all 9 classes in `:updater` | Direct composable coroutine launching inside `SettingsView.kt` |
| **Voice** | **Permanently disabled** (`VoiceAvailability = false`, manifest stripped, WebRTC `.so` excluded, WebView voice denied/hidden) | `:feature:voice` (compiled library only; must never become reachable at runtime) |
| **Shared Design System & Infra** | `OpenCodeTheme`, `OpenCodeTypography` (`Vazirmatn` + `JetBrains Mono` + `LtrCodeSubtree`), `OpenCodeSurfaces`, `OpenCodeIcon`/`SFSymbol`, `HapticsClient`, `AppLog`, `DependencyValues` (`:core`), `WireFixture` (`:server`) | Upstream `Store`/`Reducer` TCA in `AppFeature*.kt` (used as root `AppView` host + upstream test suite) |

---

## 4. Complete 17-Module & Directory Map

The Gradle project in `android/settings.gradle.kts` has **exactly 17 modules**:

| Module | Layer | Key Responsibilities & Entry Points |
|---|---|---|
| `:app` | Production Shell | `MainActivity`, `OpenCodeApplication`, `AppDependencies`, `AppView`, `EmbeddedAppShell`, `OpenVibeEngineCoordinator`, `UpdaterCoordinator`, `OpenVibeControlRoomShell`, `HomeScreen`, `WebScreen`, `SettingsScreen`, `OpenChamberWebView`, `OpenChamberWebViewPool`, `WebSessionAuthenticator`, `WebSessionProfiles`, `DeepLinkIntentRouter`, `PermissionDecisionBroadcastReceiver`, `verify16KbElfAlignment` task |
| `:core` | Zone-1 Primitives + Shared UI | `EncryptedCredentialsVault`, `OpenVibePreferencesRepository` (21 keys), `RemoteChamberStore`, `AllowedOrigin`, `OpenVibeCoreDatabase` (9 Room tables, `BundledSQLiteDriver`), `StorageRetentionPruner`, `AtomicFilePersistence`, `LockOrderTracker`, `MonotonicClock`, `ThermalMitigationRegistry`, `DeclaredStub`, `OpenVibeWorkspaceUiState`; upstream `DependencyValues`, `VoiceAvailability`, `HapticsClient`, `OpenCodeTheme`/`Typography` (fonts `jetbrains_mono_*`, `vazirmatn_*`), `AppLog`, `Store`/`Reducer`, `HapticsAuditTests` |
| `:engine` | Zone-1 PRoot & FGS Runtime | `AssetRootfsVerifyAndExtractor`, `ProotSeccompSelfTester`, `EngineBootstrapController`, `OpenChamberServerManager`, `OpenChamberLaunchSpecBuilder`, `OpenChamberPorts`, `ProotProcessScanner`, `SafeGuestFileIo`, `GuestConfigSynthesizer`, `DnsResolverSynchronizer`, `LoopbackPortAllocator`, `EngineLifecycleRepository`, `EngineForegroundService` (`specialUse`), `EngineControlBroadcastReceiver`, `NotificationDismissRestoreReceiver`, `BootRecoveryCheckReceiver`, `TelemetryNotificationController`, `EngineTelemetryMapper`, `OemBatteryRescueRouter`, plus legacy `ProotCommandSpecificationBuilder`/`ProcessTreeSupervisor`/`GuestPortScanner` |
| `:workspace` | Storage & Lock Layer | `DirectPhoneStorageManager` (live), `WorkspaceLockCoordinator`, `PersistedLockStore`, `EditorBufferPreTurnGate`, `ManualWorkspaceFileWriter`, `PauseAndEditReconciler`, `FastDocumentsTreeScanner`, `HeavyDependencyPolicyController`, `SafProjectRegistry`, `InternalWorkspaceFileObserver`, `DeferredSafDeltaQueue`, `SafContentChangeTracker`, `ThreeWayMerkleReconciler`, `SafBidirectionalSyncEngine` |
| `:resilience` | Zone-1 Proxies, SSRF, Vault Brokers & Thermal | `HostResilienceInterceptor`, `CustomEndpointSsrfGuard`, `FaultClassifier`, `PreFlushWalAndSnapshotStore`, `SystemPromptGuardrailInjector`, `HostGitHttpProxy`, `HostCredentialHelperServer`, `SshAgentBridgeServer`, `UnixSocketServerTransport`, `CredentialVaultCatalogStore`, `ThermalMonitorRepository`, `NetworkResilienceCoordinator`, `LiveReasoningPreviewRepository`, `PreviewLoopbackProxy` |
| `:recovery` | Crash Forensics & Recovery | `LmkdForensicsCollector` (live cold-start notices), `ContextSnapshotStore` (7-record encrypted WAL), `CrashWorkspaceAuditor`, `OpenCodeSqliteSessionInspector` (read-only WAL scratch copy), `ContinuationPromptBuilder`, `LmkdRecoveryCoordinator` |
| `:updater` | Autonomous GitHub Updater | Exact 9 classes: `UpdateManifestPoller`, `UpdateSignatureVerifier` (4-gate ECDSA P-256), `ResumableApkDownloader`, `InstallPermissionCoordinator`, `PreUpdateEngineQuiescer`, `PackageInstallerSessionExecutor`, `UpdateInstallStatusReceiver`, `PackageReplacedReceiver`, `PostUpdateMigrationOrchestrator` |
| `:server` | OpenCode V2 Client & Wire Models | Upstream `OpenCodeClient`, `OpenCodeTransport`, `OpenCodeServer`, `WireDecoders`, `WireFixture` (`testFixtures`), plus OpenVibe `AfUnixBridgeSocketFactory` (`EmbeddedRoutingSocketFactory`) |
| `:feature:settings` | Settings & Update Sheet | Live `AutonomousUpdateBottomSheet`, plus `ApiProviderSettingsSheet`, `CredentialsVaultScreen`, `LegacyCredentialImportSheet`, upstream `SettingsFeature`/`SettingsView` |
| `:feature:system`, `:feature:media`, `:feature:composer`, `:feature:transcript`, `:feature:drawer`, `:feature:session` | Upstream & M17–M21 Native Feature Modules | Compiled, linted, and unit/instrumented tested (`PriorityStatusBannerStack`, `EngineTelemetryTopBar`, banners, `VirtualizedTerminalCanvas`, `LocalWebPreviewSheet`, `ManualCodeEditorScreen`, `SideBySideAndUnifiedDiffViewer`, `PromptComposerDock`, `InlinePermissionApprovalCard`, etc.); voice paths gated off |
| `:feature:voice` | Disabled Upstream Module | Compiled only; runtime disabled via `VoiceAvailability = false`; manifest services/permissions stripped; `libjingle_peerconnection_so.so` excluded from APK |
| `:devtools` | Debug Overlay | Upstream `DevTools` / `DevToolsOverlay` (inert outside debug unless Developer Mode enabled) |
| `rootfs-builder/` | Native & Guest Build Pipeline | `build_rootfs.sh`, `build_proot_ndk.py`, `verify_elf_and_doc01.py`, `native/proot-patches/`, `overlay/` (`android-shim.cjs`, `policy.json`, `openvibe-opencode-bridge.mjs`, `git-credential-openvibe`, 27 shims, `npmrc`, `pip-openvibe-pure-allowlist.txt`) |
| `.github/workflows/` | CI & Signed Release Pipelines | `ci.yml` (policy, tests, lint, rootfs cache, APK + 16-KB ELF gate), `release.yml` (tag/dispatch only, signed APKs + ECDSA P-256 `manifest.json.sig` + CycloneDX 1.5 SBOM + `SHA256SUMS.txt`) |

---

## 5. Two-Zone Security Model & Hardening Architecture

### 5.1 Honest Threat Model
- **Zone 1 (Android Host)** holds all long-lived credentials, Keystore keys, Room DB, DataStore, and proxy servers.
- **Zone 2 (PRoot Guest)** executes Node.js, OpenCode, and agent shell tools. Because PRoot runs under the **same Android UID** as Zone 1 (unrooted Android does not grant user namespaces or `CLONE_NEWNET`), PRoot is **defense-in-depth** against accidental secret leakage, prompt injection, and hostile repo configs (`OPENCODE_DISABLE_PROJECT_CONFIG=1`, `"plugins": []`, `"mcp": {}`) — **not** an unbreakable kernel sandbox against a native zero-day exploit.
- **Never claim or design around false kernel isolation.** Instead, enforce every defense-in-depth boundary strictly:
  1. **Zero raw secrets in Zone 2:** Raw BYOK keys, Git PATs, SSH private keys, and remote chamber passwords stay exclusively inside `EncryptedCredentialsVault` (Zone 1).
  2. **Zero secrets in PRoot `argv` or host env:** `OpenChamberLaunchSpecBuilder` clears `hostEnv`, keeps `PROOT_WITH_LIBANDROID_SHMEM` unset, omits `OPENCODE_CONFIG_CONTENT` from argv (OpenCode reads read-only `/run/openvibe-config/opencode.json`), and writes `OPENCHAMBER_UI_PASSWORD` to a `0400` `O_NOFOLLOW` file read by `/bin/sh -c` before `exec`.
  3. **Read-only `/run/openvibe-config` (`-EROFS`):** Enforced by PRoot Patch B (`0002-erofs-ro-config-guard.patch`) using canonical `OPENVIBE_RO_CONFIG_HOST_DIR`.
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
- **Clipboard safety:** Cap copied logs/text (e.g., `<= 128 KiB` UTF-8) and wrap `ClipboardManager.setPrimaryClip` in `runCatching` to avoid `TransactionTooLargeException`.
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
- **DO NOT** return Early-200 HTTP responses before upstream headers arrive, or add competing multi-stage host-side HTTP retry loops duplicating OpenCode `v2.5.1`'s retry engine (`SRV-10`).
- **DO NOT** use legacy OpenCode tool names (`"bash"`, `"task"`). Use canonical V2 names (`"shell"`, `"subagent"`).
- **DO NOT** shrink `POST_SWAP_DEEP_SMOKE_TIMEOUT_MS` below `30_000L` ms or treat `HTTP 503` during DB migration as fatal.
- **DO NOT** reference `/opt/opencode/bin/bun` or `opencode serve --service`.
- **DO NOT** set `PROOT_WITH_LIBANDROID_SHMEM` to any value (not even `false` or `0`) — it MUST remain **unset**.
- **DO NOT** add `firebaseMessaging`, FCM services, or Play Services messaging dependencies.
- **DO NOT** use `DocumentFile` in `:workspace`.
- **DO NOT** use `LD_PRELOAD` or read `/proc/net/tcp` / `/proc/net/tcp6` in `:engine`, `:server`, or `:resilience`.
- **DO NOT** re-enable or expose `RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, `FOREGROUND_SERVICE_MICROPHONE`, `ACCESS_LOCAL_NETWORK`, `android.hardware.microphone`, `VoiceCallService`, `DictationRecordingService`, `StartCallTileService`, `BackgroundCallActivity`, `libjingle_peerconnection_so.so`, or any visible mic/voice UI.
- **DO NOT** add `LeftToRight` configuration overrides to `MainActivity`, `ShareActivity`, or `AskOpenCodeActivity`.
- **DO NOT** leave any `@DeclaredStub` annotation in `src/main/{kotlin,java}` across any of the 17 modules (`CI-STUB-01`).
- **DO NOT** call `Vibrator`, `VibrationEffect`, `performHapticFeedback`, `LocalHapticFeedback`, or `HapticFeedbackConstants` directly in `src/main/` (`HapticsAuditTests` will fail CI).
- **DO NOT** weaken `network_security_config.xml` to permit global cleartext HTTP, or trust user certificates outside `<debug-overrides>`.
- **DO NOT** attach `@JavascriptInterface` globally to `OpenChamberWebView` or expose `OpenVibeBridge` to remote chambers or `*.cloudflareaccess.com`.
- **DO NOT** pass raw secrets (`OPENCHAMBER_UI_PASSWORD`, `OPENCODE_CONFIG_CONTENT`, API keys, PATs) on PRoot command-line argv, in logs, or in Compose UI state.
- **DO NOT** bind-mount the entire `/storage/emulated/0` or allow `/storage/<vol>/Android`, `Android/data`, `Android/obb`, `/data`, `/system` in `DirectPhoneStorageManager`.
- **DO NOT** interpolate `${{ ... }}` directly inside `run:` shell/Python blocks in `.github/workflows/*.yml`, export signing secrets into `$GITHUB_ENV`, use unpinned mutable GitHub Action tags (`@v4` without 40-char SHA), or re-add `push.branches: [main]` to `release.yml`.
- **DO NOT** commit `*.tar.zst`, `*.apk`, `*.keystore`, `*.jks`, `.env*`, or `local.properties` into Git.
- **DO NOT** weaken or mock away the system under test in unit/instrumentation tests just to make CI green.

---

## 8. Hard-Won Platform, Android & Testing Gotchas

Read these before debugging — every single one was discovered empirically on real Android 13/15 devices, Windows/Linux hosts, and CI:

1. **`HapticsAuditTests` only triggers on POSIX paths (`"/src/main/" in it.path`):** On Windows hosts, `HapticsAuditTests` can appear to pass because paths use `\`, then fail on Linux CI! Always use `HapticsClient` and check for `LocalHapticFeedback`/`performHapticFeedback` before pushing.
2. **Robolectric SunJCE & Bundled SQLite `ClassLoader` Collisions:** Loading `sqliteJni` or SunJCE `Cipher`/`KeyGenerator` across both plain JUnit (`AppClassLoader`) and Robolectric (`SandboxClassLoader`) in the same worker throws `SecurityException: Framework jar verification can not be initialized` or `UnsatisfiedLinkError`. Keep `forkEvery = 1` on `tasks.withType<Test>()` in modules that mix them (`:app`, `:core`, `:feature:settings`, `:recovery`, `:updater`), run real JCA AES-GCM tests in plain JUnit4, use a pure-Kotlin `VaultCipherBackend` in Robolectric Room tests, and test real `AndroidKeyStoreCipherBackend` in `androidTest`.
3. **Windows Host Test Quirks (Linux CI Is Authoritative):**
   - AndroidX DataStore `File.renameTo` fails to overwrite `.preferences_pb` on Windows NTFS — use an in-memory `DataStore<Preferences>` in host JVM tests that mutate prefs repeatedly, and verify real `PreferenceDataStoreFactory` on Android/AVD.
   - Upstream `:core` `TraceTests.kt` can fail on Windows NTFS path/file locking outside `ai.openvibe.*`.
   - `DirectPhoneStorageManagerTests` and some `OpenChamberServerManagerTests` assert POSIX `/` paths and reject `:` in bind paths (so Windows `C:\` temp dirs trigger the colon guard). Run full suite on Linux/WSL/CI for authoritative results.
4. **Robolectric `StructStat` Zero Stub:** Under Robolectric, `Os.fstat(fd)` returns a stubbed `StructStat` with `st_mode == 0`. `SafeGuestFileIo` intentionally treats `st_mode == 0` (stub only) distinctly from real `ErrnoException`s (which fail closed). Always test `O_NOFOLLOW | O_NONBLOCK` + `S_ISREG` + `fchmod` on a real Android AVD too.
5. **Pooled `WebView` Detached `View.post` Trap:** Calling `View.post { ... }` on an `OpenChamberWebView` while detached from a window silently stalls/drops callbacks until re-attached. Always dispatch through `Handler(Looper.getMainLooper())` with `!isDestroyed` checks.
6. **`WebViewCompat.setProfile` Must Run First:** Calling `setProfile` after `addWebMessageListener` or `addDocumentStartJavaScript` can fail or desync cookies. Keep `onConfigureProfile` at the very start of `OpenChamberWebView` construction.
7. **Node.js `os.networkInterfaces()` SELinux `EACCES`:** Android SELinux blocks netlink interface enumeration in guest Node.js. `NODE_OPTIONS=--require /opt/openvibe/android-shim.cjs` intercepts strictly netlink permission errors (`EACCES`, `EPERM`, `ENOTSUP`, `EAFNOSUPPORT`, `EOPNOTSUPP`, including inside `ERR_SYSTEM_ERROR.info.code`) and returns `{ lo: [127.0.0.1, ::1] }` while rethrowing unrelated errors (`ENOMEM`, `EINVAL`, `TypeError`).
8. **POSIX `AF_UNIX sun_path` 108-Byte Limit:** Host paths to `opencode.sock`, `broker.sock`, and `ssh-agent.sock` MUST stay `<= 107` bytes. Keep AVD instrumentation test directories short (e.g., `<filesDir>/m7`, `<filesDir>/m24`).
9. **Uncheckpointed WAL `opencode.db` After `SIGKILL`:** Plain `SQLITE_OPEN_READONLY` cannot recover an uncheckpointed `-wal`/`-shm` file. `OpenCodeSqliteSessionInspector` copies `{opencode.db, -wal, -shm}` to an isolated temp scratch dir to replay WAL and run `PRAGMA quick_check;` while touching **0 bytes** of real `opencode.db`.
10. **Library `androidTest` Cleartext for Loopback `MockWebServer`:** Library test APKs (`:resilience`, `:recovery`, `:updater`) do not inherit `:app`'s `network_security_config.xml`. Place `android:usesCleartextTraffic="true"` strictly in `src/androidTest/AndroidManifest.xml`, never `src/main/`.
11. **`:app` Instrumentation Package Suffix & `adb install` Checks:** The `emulatorDevDebug` test runner is `ai.openvibe.android.debug.test/androidx.test.runner.AndroidJUnitRunner` (note `.debug`). Always verify the exit code of `adb install -r -t` so an `adb` glitch never leaves a stale APK installed.
12. **PRoot Rootfs `/dev/*` Nodes:** `build_rootfs.sh` strips `/dev/*`, `/proc/*`, and `/sys/*` inside the staging directory before packing so unprivileged tar extraction never needs `CAP_MKNOD` (PRoot bind-mounts host `/dev` at runtime).
13. **Low-RAM (16 GB) Host Gradle + Emulator Discipline:** Stop Gradle daemons (`./gradlew --stop`) before booting an AVD, never run two AVDs simultaneously, and pass `--no-parallel --max-workers=1 --console=plain` whenever a Gradle build runs alongside an emulator.
14. **Gradle Configuration Cache & Offline Robolectric SDKs:** `android/gradle.properties` enables `org.gradle.configuration-cache=true`. Keep custom Gradle tasks (`Verify16KbElfAlignmentTask`, `Extract*HostSqliteNativesTask`, `verifyNoDeclaredStubs`) configuration-cache-safe. Robolectric offline SDKs (API 34 + 35) are staged automatically by `prepareRobolectricSdks` in `android/build.gradle.kts`.

---

## 9. Build, Test & Verification Playbook

### 9.1 Prerequisites & Toolchain Pins
- **JDK:** OpenJDK **17** (`jvmToolchain(17)`).
- **Android SDK:** `compileSdk = 37` (`minorApiLevel = 1`), `build-tools;37.0.0`, `platforms;android-37.1`, `platforms;android-35`, `platforms;android-33`, `platform-tools`, **NDK `28.2.13676358`**.
- **Rootfs builds (Linux / WSL 2 only, only when editing `rootfs-builder/`):** `mmdebstrap`, `qemu-user-static`, `binfmt-support`, `zstd`, `xz-utils`, `curl`, `python3`, `llvm-strip` / `binutils`, `node 24+` (only for optional local script tests).
- **Rootfs archives:** `rootfs-arm64-v8a.tar.zst` and `rootfs-x86_64.tar.zst` are git-ignored. Unit tests and lint run **without** building rootfs archives; full APK assembly (`assembleArm64Release`, `assembleEmulatorDevDebug`) and `verify16KbElfAlignment` require them (generated via `./rootfs-builder/build_rootfs.sh all`).

### 9.2 Fast Targeted Unit Tests (During Development)
```bash
cd android
# Example: test a single module quickly
./gradlew :core:testDebugUnitTest --console=plain
./gradlew :workspace:testDebugUnitTest --console=plain
./gradlew :engine:testDebugUnitTest --console=plain
./gradlew :resilience:testDebugUnitTest --console=plain
./gradlew :app:testEmulatorDevDebugUnitTest --tests "ai.openvibe.android.web.*" --console=plain
```

### 9.3 Exact CI Unit Test, Stub & Lint Gate (Run Before Every PR)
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
If you modified any `:feature:*` module, also run:
```bash
./gradlew :feature:settings:testDebugUnitTest :feature:settings:lintDebug --console=plain
# (Repeat for any touched :feature:{system,media,composer,transcript,drawer,session})
```

### 9.4 Compile Instrumentation Test APKs (CI Gate)
```bash
cd android
./gradlew \
  :core:assembleDebugAndroidTest \
  :workspace:assembleDebugAndroidTest \
  :engine:assembleDebugAndroidTest \
  :app:assembleEmulatorDevDebugAndroidTest \
  --no-parallel --max-workers=2 --console=plain
```

### 9.5 Build Release/Dev APKs & Run 16-KB ELF + DOC-01 Gate
*(Requires `rootfs-arm64-v8a.tar.zst` and `rootfs-x86_64.tar.zst` under `android/app/src/{arm64,emulatorDev}/assets/runtime/`.)*
```bash
cd android
./gradlew \
  :verifyNoDeclaredStubs \
  :app:assembleArm64Release \
  :app:assembleEmulatorDevDebug \
  :app:assembleEmulatorDevRelease \
  :app:verify16KbElfAlignment \
  --no-parallel --max-workers=2 --console=plain
```
Expected markers:
- `CI-STUB-01 PASSED: 0 @DeclaredStub annotations in main sources across 36 module source trees.`
- `[M04 GATE PASSED]` verifying all 9 `.so` libs per APK, all `arm64-v8a` guest ELFs, 27 shims, 0 compilers, `/etc/opencode` absent, `.meta` SHA-256 & `@openchamber/web` version parity, and constitution sentinel.

### 9.6 Live Android Emulator (`x86_64`, API 33 & API 35) Instrumentation Verification
Build APKs first, stop Gradle daemon (`./gradlew --stop`), boot a single `x86_64` AVD (`google_apis/x86_64`, API 35 or `minSdk` API 33), install with exit-code verification, and run instrumentation suites:

```bash
# Install :app debug + androidTest APKs
adb install -r -t android/app/build/outputs/apk/emulatorDev/debug/app-emulatorDev-debug.apk
adb install -r -t android/app/build/outputs/apk/androidTest/emulatorDev/debug/app-emulatorDev-debug-androidTest.apk

# Core E2E instrumentation suites in :app
adb shell am instrument -w -e class ai.opencode.app.OpenVibeM01LaunchTest \
  ai.openvibe.android.debug.test/androidx.test.runner.AndroidJUnitRunner

adb shell am instrument -w -e class ai.openvibe.android.app.M24OpenChamberIntegrationInstrumentedTest \
  ai.openvibe.android.debug.test/androidx.test.runner.AndroidJUnitRunner

adb shell am instrument -w -e class ai.openvibe.android.app.M17AdaptiveUiAndRtlInstrumentedTest \
  ai.openvibe.android.debug.test/androidx.test.runner.AndroidJUnitRunner

adb shell am instrument -w -e class ai.openvibe.android.app.M22RealAgentLoopInstrumentedTest \
  ai.openvibe.android.debug.test/androidx.test.runner.AndroidJUnitRunner

# Example library module suite (:engine FGS test)
adb install -r -t android/engine/build/outputs/apk/androidTest/debug/engine-debug-androidTest.apk
adb shell am instrument -w -e class ai.openvibe.android.engine.M08ForegroundServiceInstrumentedTest \
  ai.openvibe.android.engine.test/androidx.test.runner.AndroidJUnitRunner

# Check for uncaught crashes
adb logcat -d -s AndroidRuntime:E
```
Key instrumentation suites across modules:
- `:app`: `OpenVibeM01LaunchTest`, `OpenVibeM04AssetSmokeTest`, `M05RealRootfsInstrumentedTest`, `M07RealDaemonInstrumentedTest`, `M13RealProotRecoveryInstrumentedTest`, `M15RealProotGitBrokerInstrumentedTest`, `M17AdaptiveUiAndRtlInstrumentedTest`, `M18TerminalAndWebPreviewInstrumentedTest`, `M19EditorDrawerAndDiffInstrumentedTest`, `M20TranscriptAndComposerInstrumentedTest`, `M21OverlaySheetsAndBannersInstrumentedTest`, `M22RealAgentLoopInstrumentedTest`, `M24OpenChamberIntegrationInstrumentedTest`
- `:core`: `M02CoreInstrumentedTest`, `M03DatabaseInstrumentedTest`
- `:engine`: `M08ForegroundServiceInstrumentedTest`
- `:workspace`: `M09WorkspaceLockInstrumentedTest`, `M10SafRegistryInstrumentedTest`, `M11MerkleSyncInstrumentedTest`
- `:resilience`: `M06ResilienceInstrumentedTest`, `M12NetworkResilienceInstrumentedTest`, `M14ThermalMonitorInstrumentedTest`, `M15GitSshBrokerInstrumentedTest`
- `:recovery`: `M13RecoveryModuleInstrumentedTest`
- `:updater`: `M16UpdaterInstrumentedTest`

### 9.7 Script, Workflow & Resource Sanity Checks
```bash
# Rootfs script & JS shim checks
bash -n rootfs-builder/build_rootfs.sh
node --check rootfs-builder/overlay/opt/openvibe/android-shim.cjs
python3 -m py_compile rootfs-builder/verify_elf_and_doc01.py

# Workflow YAML syntax check
python3 -c 'import yaml, glob; [yaml.safe_load(open(f)) for f in glob.glob(".github/workflows/*.yml")]; print("YAML OK")'
```

---

## 10. Rootfs Builder, PRoot NDK & 16-KB ELF Alignment

### 10.1 Rebuilding Guest Rootfs Archives (Linux / WSL 2)
```bash
# Build both arm64-v8a and x86_64 rootfs archives + .meta + .packages sidecars
./rootfs-builder/build_rootfs.sh all
# Or single ABI:
./rootfs-builder/build_rootfs.sh arm64-v8a
./rootfs-builder/build_rootfs.sh x86_64
```
What `build_rootfs.sh` guarantees:
- Pinned SHA-256 verification on both downloads and cached tarballs for `opencode` (`v2.5.1`) and `node` (`v24.24.0`).
- Deterministic `SOURCE_DATE_EPOCH`, deterministic `tar` ownership/ordering/PAX headers, `zstd --ultra -22 --long=27 -T1` compression.
- Aggressive zero-breakage size hygiene: `llvm-strip --strip-unneeded` on `/usr/local/bin/node`, strips `.pyc`/`.pyo`, `var/cache/debconf/*`, `corepack`, `libfff_c.so`, `node_modules` `.d.ts`/`.ts`/`.tsx`/`.md`/`.map` (preserving `@openchamber/sdk/scripts/*.ts` bin entries), symlinks duplicate `@vscode/ripgrep` → `/usr/bin/rg` and duplicate `git`/`scalar`/`git-shell` copies, trims Perl `.h`/`.pod`/CJK-EBCDIC `Encode`, trims non-UTF-8/Latin-1 `gconv` modules, empties `/dev/*`, `/proc/*`, `/sys/*`.
- Emits `.meta` (tracked in Git — must stay synced with `OpenVibeM04PipelineTests` and `verify_elf_and_doc01.py`) and `.packages` sidecar (`dpkg-query`) for release SBOM accuracy.

### 10.2 Rebuilding `libproot.so` & `libproot_loader.so`
Only needed when modifying `rootfs-builder/native/proot-patches/` or updating PRoot/talloc:
```bash
python3 rootfs-builder/build_proot_ndk.py
```
Must preserve:
- Static `libtalloc` (`DT_NEEDED ⊆ {libc.so, libdl.so}`)
- `PROOT_UNBUNDLE_LOADER`, `PROOT_DISABLE_LOADER_32BIT`, `PROOT_WITH_LIBANDROID_SHMEM` **unset**
- `-march=armv8-a` (zero ARMv8.1 LSE instructions)
- `-z,max-page-size=16384,-z,common-page-size=16384` (16-KB ELF alignment on both `libproot.so` and `libproot_loader.so`)
- Patch B (`0002-erofs-ro-config-guard.patch`) returning `-EROFS` for mutating syscalls targeting `OPENVIBE_RO_CONFIG_HOST_DIR`.

### 10.3 Upgrading Upstream Bundled Runtimes (`@openchamber/web`, `opencode`, `node`)
Never bump bundled runtimes blindly:
1. Update version + verified upstream SHA-256s in `rootfs-builder/build_rootfs.sh`.
2. Update `OpenVibeM04PipelineTests.kt` (and verify `verify_elf_and_doc01.py` dynamic parsing).
3. Rebuild both ABIs via `./rootfs-builder/build_rootfs.sh all` and run `:app:verify16KbElfAlignment`.
4. Run live AVD E2E tests (`M05RealRootfsInstrumentedTest`, `M07RealDaemonInstrumentedTest`, `M13RealProotRecoveryInstrumentedTest`, `M22RealAgentLoopInstrumentedTest`, `M24OpenChamberIntegrationInstrumentedTest`) on **both API 33 and API 35**.
5. Check forward-only SQLite migration compatibility in `opencode` against `PostUpdateMigrationOrchestrator` rollback before upgrading major/minor `opencode` versions.
6. Update `THIRD_PARTY_LICENSES.md` and `README.md`.

---

## 11. CI/CD, Versioning, Licensing & PR Checklist

### 11.1 Strict Commit Version-Bump Rule (CI-Enforced!)
Every PR or push to `main` that changes **more than 5 lines** outside `android/gradle.properties` **MUST** increment both fields in `android/gradle.properties`:
- `OPENVIBE_VERSION_CODE`: increment by `+1` (strictly greater than base commit; never reuse or decrement).
- `OPENVIBE_VERSION_NAME`: bump the patch (or minor/major) version (e.g., `0.1.19` → `0.1.20`).

Commits changing `<= 5` lines outside `android/gradle.properties` do not require a bump.

### 11.2 Licensing, DCO Sign-Off & SPDX Headers
- **License:** Original OpenVibe code (`ai.openvibe.*`, `rootfs-builder/`, docs) is licensed under **Apache License 2.0** (`LICENSE`).
- **DCO 1.1 (`CONTRIBUTING.md`):** Sign off every commit with `git commit -s` (`Signed-off-by: Name <email>`).
- **SPDX header on every new OpenVibe source file:**
  - Kotlin / Java / JS: `// SPDX-License-Identifier: Apache-2.0` (line 1)
  - Shell / Python: `# SPDX-License-Identifier: Apache-2.0` (line 2, directly under shebang)
- **Third-party inventory:** If you add or upgrade a library, font, binary, or bundled package, update `THIRD_PARTY_LICENSES.md`.
- **Trademarks & Security:** Respect `TRADEMARKS.md` for forks and report security vulnerabilities privately via GitHub Security Advisories (`SECURITY.md`).

### 11.3 Release Workflow Rules
- `.github/workflows/ci.yml` runs on every PR and push to `main`.
- `.github/workflows/release.yml` runs **only** on version tag pushes (`v*`, where `TAG == v${OPENVIBE_VERSION_NAME}`) or manual `workflow_dispatch`.
- All GitHub Actions in `.github/workflows/*.yml` MUST remain pinned to **immutable 40-char commit SHAs** with version comments, use least-privilege `permissions:`, pass dynamic values through step `env:` (never `${{ ... }}` inside `run:`), and keep signing secrets step-scoped with `if: always()` cleanup.

### 11.4 Pre-PR Checklist for AI Agents
Before opening a PR or committing to `main`, verify every item:
- [ ] Read every modified file in full; verified real runtime callers (no orphaned/dead features).
- [ ] Checked all [Section 7 Hard Rules](#7-what-you-must-not-do-hard-rules--auto-fail-regressions) (zero raw haptics, zero `@DeclaredStub`, zero `Ed25519`, zero voice/FCM/LAN leaks, zero secrets in argv/UI/logs, `SafeGuestFileIo` for guest-writable files).
- [ ] Added/updated both `values/strings.xml` and `values-fa/strings.xml` for any new user-facing copy, with `LtrCodeSubtree` on technical substrings and `>= 48.dp` touch targets.
- [ ] Added focused unit tests (and instrumentation tests for PRoot/WebView/Keystore/Room/FGS changes).
- [ ] Ran the [Section 9.3 CI Unit Test, Stub & Lint Gate](#93-exact-ci-unit-test-stub--lint-gate-run-before-every-pr) — 0 test failures, 0 lint errors, 0 `@DeclaredStub`.
- [ ] If touching `rootfs-builder/`, verified `bash -n`, `node --check`, `py_compile`, rootfs rebuild, and `:app:verify16KbElfAlignment`.
- [ ] Bumped `OPENVIBE_VERSION_CODE` and `OPENVIBE_VERSION_NAME` in `android/gradle.properties` (if diff `> 5` lines).
- [ ] Included SPDX header on new OpenVibe files and `Signed-off-by:` DCO trailer (`git commit -s`).
