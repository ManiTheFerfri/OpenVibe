<p align="center">
  <img src="assets/openvibe-banner.png" width="760" alt="OpenVibe — On-device coding agent workspace for Android" />
</p>

<h1 align="center">OpenVibe</h1>

<p align="center">
  <b>A full coding agent workspace, right in your pocket — no root, no Termux, no cloud VM</b>
</p>
<p align="center">
  Run <b>Debian 13</b>, <b>OpenCode</b>, and <b>OpenChamber Mobile</b> directly on your Android phone, or switch seamlessly to remote workstations.
</p>

<div align="center">

  <a href="https://github.com/ManiTheFerfri/OpenVibe/releases/latest"><img src="https://shieldcn.dev/github/release/ManiTheFerfri/OpenVibe.svg?theme=amber&mode=dark" alt="Latest Release" /></a>
  <img src="https://shieldcn.dev/badge/Stack-Kotlin%20%7C%20Compose%20%7C%20PRoot%20%7C%20Node%2024.svg?theme=amber&mode=dark" alt="Stack" />
  <img src="https://shieldcn.dev/badge/Platform-Android%2013%2B%20(64--bit).svg?theme=amber&mode=dark&logo=android" alt="Platform" />
  <a href="LICENSE"><img src="https://shieldcn.dev/github/license/ManiTheFerfri/OpenVibe.svg?theme=amber&mode=dark" alt="License" /></a>

</div>

<br>

## <img src="https://api.iconify.design/lucide/telescope.svg?color=%23F59E0B" width="20" height="20">&nbsp; The Problem

Running a serious AI coding agent on a phone is far harder than it should be. Today's options each break down in a different way.

<table width="100%">
  <tr>
    <td width="33%" valign="top" align="center">
      <br>
      <h3 align="center"><img src="https://api.iconify.design/lucide/cloud-off.svg?color=%23F59E0B" width="18" height="18">&nbsp; Cloud Lock-In</h3>
      <p align="center">Most mobile coding tools are thin wrappers around a paid remote VM or desktop tunnel. No internet, no workspace.</p>
      <br>
    </td>
    <td width="33%" valign="top" align="center">
      <br>
      <h3 align="center"><img src="https://api.iconify.design/lucide/wrench.svg?color=%23F59E0B" width="18" height="18">&nbsp; Fragile Setups</h3>
      <p align="center">DIY Termux environments take hours of manual proot, Node, and npm setup — and break on permissions, seccomp, or Android process kills.</p>
      <br>
    </td>
    <td width="33%" valign="top" align="center">
      <br>
      <h3 align="center"><img src="https://api.iconify.design/lucide/key-round.svg?color=%23F59E0B" width="18" height="18">&nbsp; Exposed Secrets</h3>
      <p align="center">Dropping raw API keys, Git PATs, and SSH keys into guest dotfiles hands every shell command and package script full access to your credentials.</p>
      <br>
    </td>
  </tr>
</table>

<br>

## <img src="https://api.iconify.design/lucide/cpu.svg?color=%23F59E0B" width="20" height="20">&nbsp; The Solution

OpenVibe treats mobile coding as a **runtime isolation and ergonomics problem**. The APK ships a complete, deterministic **Debian 13 (`trixie`)** userspace with **Node.js `v24.24.0`**, **`@openchamber/web@2.10.2`**, **`node-pty`**, and **`opencode v2.5.1`** — zero runtime `npm install`, zero root required. A hardened Kotlin/Compose **Control Room** keeps every secret inside Android Keystore while **OpenChamber Mobile** runs in profile-isolated WebViews directly over your phone's folders.

### How it works

<p align="center">
  <img src="assets/openvibe-architecture.png" width="760" alt="OpenVibe Two-Zone Architecture Diagram" />
</p>

1. **Bootstrap & verify:** On first launch, OpenVibe streams and SHA-256-verifies the bundled `rootfs-<abi>.tar.zst` archive atomically, checks 16-KB ELF alignment and kernel compatibility (`>= 3.18`), and caches automatic `PROOT_NO_SECCOMP=1` (`SIGSYS`) fallback per device fingerprint.
2. **Mount only what's needed:** Using Android **All Files Access** (`MANAGE_EXTERNAL_STORAGE`), `/storage/emulated/0/OpenVibe/projects` — or **any local folder** chosen via the system folder picker — is bind-mounted directly into PRoot with FUSE-safe Git defaults (`fileMode = false`, `symlinks = false`, `createObject = rename`). Need full POSIX symlinks? Switch to the built-in `~/projects-private` sandbox.
3. **Broker secrets from Zone 1:** The guest receives a read-only `/run/openvibe-config/opencode.json` (`-EROFS`) with **zero raw API keys**. Provider auth, Git HTTPS PATs, and SSH agent signing are injected exclusively on the trusted Android host via constant-time-authenticated loopback proxies and `0600` `AF_UNIX` (`SO_PEERCRED`) sockets.
4. **Work in OpenChamber Mobile:** Pooled `MULTI_PROFILE`-isolated Android `WebView`s render `/mobile.html` for both the local on-device engine and any **remote OpenChamber workstations** — complete with IME handling, keyboard `image/*` paste, file upload/download, and instant return to the native Control Room.
5. **Stay alive & recover cleanly:** A `specialUse` foreground service, thermal hysteresis self-mitigation, stale PID-registry recovery, LMKD crash forensics, and an ECDSA P-256 signed self-updater keep long coding sessions reliable on real phones.

> **OpenCode Zen by default:** Out of the box, only **OpenCode Zen** is enabled and paid Zen models are hidden so you can start chatting immediately with free models. Toggle other providers or paid Zen models back on anytime in **Settings** (or enable individual models inside OpenChamber).

<br>

## <img src="https://api.iconify.design/lucide/shield-check.svg?color=%23F59E0B" width="20" height="20">&nbsp; Two-Zone Security Model

OpenVibe separates the **trusted Android host control plane** from the **untrusted PRoot guest compute plane**, assuming guest shell commands and model-generated code should never see raw credentials.

| **Layer** | **Guarantee** |
| :--- | :--- |
| **Zone 1 · Keystore Vault** | API keys, Git PATs, SSH keys, and remote chamber passwords live exclusively in `EncryptedCredentialsVault` (Android Keystore AES-256-GCM with per-slot AAD). |
| **Zone 1 · Host Proxies & Brokers** | `HostResilienceInterceptor` injects provider auth and runtime guardrails on loopback; `HostGitHttpProxy` & `HostCredentialHelperServer` broker short-lived `ovgit_` tokens and PATs over `0600` `AF_UNIX` (`SO_PEERCRED`) sockets. |
| **Zone 2 · Read-Only Config (`-EROFS`)** | `/run/openvibe-config/{opencode.json, OPENVIBE_RUNTIME_RULES.md, .openchamber-ui-password}` is enforced read-only inside `libproot.so`. UI passwords are read from a `0400` file, never passed in PRoot argv. |
| **WebView Isolation** | Each local and remote chamber runs in its own `androidx.webkit` `MULTI_PROFILE` with separate cookies/storage. Remote chambers receive **zero** native JS bridge. |
| **Network & Permissions** | Non-loopback cleartext HTTP is disabled via `network_security_config.xml`. Voice/microphone permissions (`RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, `FOREGROUND_SERVICE_MICROPHONE`) and WebRTC binaries are completely stripped. |
| **Signed Self-Updates** | `:updater` validates every release manifest against a pinned **ECDSA P-256** (`SHA256withECDSA`) public key before installing via `PackageInstaller`. |

<br>

## <img src="https://api.iconify.design/lucide/layers.svg?color=%23F59E0B" width="20" height="20">&nbsp; Tech Stack

Everything ships offline in the APK for 64-bit Android (`arm64-v8a` for phones, `x86_64` for emulators). 32-bit `armeabi-v7a` is unsupported.

| **Component** | **Technology** | **Role** |
| :--- | :--- | :--- |
| **Android App** | <img src="https://skillicons.dev/icons?i=kotlin,androidstudio,gradle" valign="middle" /> | Kotlin, Jetpack Compose Material 3, Room + `BundledSQLiteDriver`, DataStore, Keystore AES-256-GCM, English & Persian RTL (`fa-IR`). |
| **Guest Linux** | <img src="https://skillicons.dev/icons?i=debian,linux" valign="middle" /> | Deterministic Debian 13 (`trixie`) `minbase` rootfs inside custom NDK-built `libproot.so` + static `libtalloc` (16-KB ELF aligned). |
| **Workspace UI** | <img src="https://skillicons.dev/icons?i=nodejs,react" valign="middle" /> | Node.js `v24.24.0` running `@openchamber/web@2.10.2` (`node-pty`) rendered inside `MULTI_PROFILE`-isolated Android `WebView`s. |
| **Agent Engine** | <img src="https://api.iconify.design/lucide/bot.svg?color=%23F59E0B" width="32" height="32" valign="middle" /> | Bundled `opencode v2.5.1` (`serve` mode) with zero runtime `npm install` and FUSE-safe Git tooling. |
| **Storage & Recovery** | <img src="https://skillicons.dev/icons?i=git,sqlite" valign="middle" /> | Direct POSIX bind mounts (`MANAGE_EXTERNAL_STORAGE`), private ext4 sandbox (`~/projects-private`), WAL snapshots & LMKD forensics. |

<br>

## <img src="https://api.iconify.design/lucide/rocket.svg?color=%23F59E0B" width="20" height="20">&nbsp; Getting Started

### Install a release

1. **Download:** Grab `openvibe-<version>-arm64-v8a.apk` (or `x86_64` for emulators) from [Releases](https://github.com/ManiTheFerfri/OpenVibe/releases/latest). Requires **Android 13+ (64-bit)**.
2. **Grant storage access (recommended):** Allow **All Files Access** on first boot so OpenVibe can work directly inside `/storage/emulated/0/OpenVibe/projects` or any folder you pick — or skip it to stay inside the private `~/projects-private` sandbox.
3. **Start coding:** Let the one-time offline rootfs extraction finish, then open the local chamber on **OpenCode Zen** free models right away — or add your own API keys, Git PAT, or remote OpenChamber workstations in **Settings**.

<details>
<summary><b><img src="https://api.iconify.design/lucide/shield.svg?color=%23F59E0B" width="16" height="16">&nbsp; Verify downloaded release artifacts</b></summary>
<br>

Every official GitHub Release publishes signed APKs, `manifest.json`, `manifest.json.sig`, `openvibe-<version>-sbom.cdx.json` (CycloneDX 1.5), `openvibe-<version>-gpl-sources.tar.gz`, and `SHA256SUMS.txt`.

```bash
# 1. Verify file integrity
sha256sum -c SHA256SUMS.txt

# 2. Verify APK Signature Scheme v2/v3
apksigner verify --verbose --print-certs openvibe-<version>-arm64-v8a.apk

# 3. Verify manifest.json.sig against the pinned ECDSA P-256 public key
printf '%s' 'MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEruiMbZ1Z0Rar8ty3+85krZlO3DfzN8VDxCXNjwbbzdb7E9HBMv96fn/nvuRXqqmu++GTcZF4H5TNN/orr26T3w==' \
  | base64 -d > openvibe_release_pub.der
openssl dgst -sha256 -verify openvibe_release_pub.der -keyform DER \
  -signature manifest.json.sig manifest.json
```

</details>

<details>
<summary><b><img src="https://api.iconify.design/lucide/hammer.svg?color=%23F59E0B" width="16" height="16">&nbsp; Build from source</b></summary>
<br>

**Prerequisites:**
- Linux or WSL 2 (Debian/Ubuntu) with `mmdebstrap`, `qemu-user-static`, `binfmt-support`, `zstd`, and Node.js `24+` (only needed to rebuild rootfs archives).
- Android SDK (Compile SDK 37 / Build Tools `37.0.0`), Android NDK `28.2.13676358`, and JDK 17.

**1. Build bundled rootfs archives (WSL 2 / Linux):**
```bash
./rootfs-builder/build_rootfs.sh all
```
Outputs deterministic rootfs assets (git-ignored `*.tar.zst` + tracked `.meta` manifests & `.packages` sidecars):
- `android/app/src/arm64/assets/runtime/rootfs-arm64-v8a.{tar.zst,meta}`
- `android/app/src/emulatorDev/assets/runtime/rootfs-x86_64.{tar.zst,meta}`

**2. Run unit tests, lint & verification gates:**
```bash
cd android
./gradlew :verifyNoDeclaredStubs \
  :core:testDebugUnitTest \
  :workspace:testDebugUnitTest \
  :engine:testDebugUnitTest \
  :resilience:testDebugUnitTest \
  :recovery:testDebugUnitTest \
  :updater:testDebugUnitTest \
  :app:testEmulatorDevDebugUnitTest \
  :app:lintArm64Release
```

**3. Build & verify APKs:**
```bash
cd android
./gradlew :app:assembleArm64Release :app:assembleEmulatorDevDebug :app:verify16KbElfAlignment
```

To sign locally with your own keystore:
```bash
export OPENVIBE_KEYSTORE_PATH=/path/to/release.jks
export OPENVIBE_KEYSTORE_PASSWORD=...
export OPENVIBE_KEY_ALIAS=...
export OPENVIBE_KEY_PASSWORD=...
cd android
./gradlew :app:assembleArm64Release
```

**CI & Release secrets:**
- **CI (`.github/workflows/ci.yml`):** Enforces version bumps (`OPENVIBE_VERSION_CODE` + `OPENVIBE_VERSION_NAME` in `android/gradle.properties`), `:verifyNoDeclaredStubs`, unit tests, lint, `androidTest` compilation, cached rootfs builds, APK assembly, and `:app:verify16KbElfAlignment`.
- **Release (`.github/workflows/release.yml`):** Requires `OPENVIBE_KEYSTORE_BASE64`, `OPENVIBE_KEYSTORE_PASSWORD`, `OPENVIBE_KEY_ALIAS`, `OPENVIBE_KEY_PASSWORD`, and `OPENVIBE_RELEASE_ECDSA_P256_PRIVKEY`.

</details>

<details>
<summary><b><img src="https://api.iconify.design/lucide/folder-tree.svg?color=%23F59E0B" width="16" height="16">&nbsp; Multi-module layout</b></summary>
<br>

| Module | Purpose |
| :--- | :--- |
| `android/app` | Control Room UI, pooled `OpenChamberWebView`, `OpenVibeEngineCoordinator`, foreground lifecycle |
| `android/core` | Preferences DataStore, Keystore AES-256-GCM vault, `RemoteChamberStore`, Room database, atomic I/O |
| `android/engine` | Rootfs verifier/extractor, PRoot seccomp self-tester, `OpenChamberServerManager`, Foreground Service |
| `android/workspace` | `DirectPhoneStorageManager` (All Files Access + POSIX folder resolver) & workspace lock/sync engines |
| `android/resilience` | Host API interceptor proxy, Git HTTPS proxy, SSH/Git credential helper, system prompt guardrails |
| `android/recovery` | Process-death crash forensics and interrupted turn recovery |
| `android/updater` | Resumable updater with ECDSA P-256 manifest verification and `PackageInstaller` orchestration |
| `android/server`, `feature/*`, `devtools` | OpenCode API client, wire models, and shared theme/feature primitives |
| `rootfs-builder` | Reproducible Debian 13 + `@openchamber/web` rootfs builder, PRoot NDK build, and 16-KB ELF verifier |

</details>

<br>

## <img src="https://api.iconify.design/lucide/map.svg?color=%23F59E0B" width="20" height="20">&nbsp; Roadmap

- [x] **Self-contained offline engine:** Debian 13 (`trixie`), Node.js `v24.24.0`, `@openchamber/web@2.10.2`, and `opencode v2.5.1` bundled in the APK
- [x] **Direct phone storage & custom folders:** All Files Access bind mounts, `OpenDocumentTree` POSIX resolver, FUSE-safe Git defaults, and private sandbox
- [x] **Remote Chambers:** Encrypted multi-server profiles with per-target `MULTI_PROFILE` cookie isolation and zero native JS bridge
- [x] **Two-Zone secret brokering:** Android Keystore AES-256-GCM vault, loopback API interceptor, Git HTTPS proxy, and `AF_UNIX` SSH/credential brokers
- [x] **OpenCode Zen defaults:** Free-only Zen models by default, toggleable paid models & extra providers with offline retry and manual-choice preservation
- [x] **Android 13+ PRoot reliability:** Automatic `PROOT_NO_SECCOMP=1` fallback, PID-reuse `EPERM` recovery, stale registry cleanup, and 16-KB ELF alignment
- [x] **Resilience & self-updates:** `specialUse` foreground service, thermal hysteresis, LMKD forensics, and ECDSA P-256 signed updates
- [x] **Full localization:** English (`en`) and Persian RTL (`fa-IR`)
- [ ] **Upstream runtime refresh:** Bump bundled `opencode` (`v2.6.x`) and `@openchamber/web` (`v2.11+`) after full migration testing
- [ ] **Even leaner runtime:** Smaller extraction footprint and reduced PRoot overhead for budget devices
- [ ] **Native Rust OpenCode server:** Adopt when upstream moves `opencode serve` itself off Bun

<br>

## <img src="https://api.iconify.design/lucide/heart-handshake.svg?color=%23F59E0B" width="20" height="20">&nbsp; Acknowledgements & Governance

OpenVibe stands on the shoulders of incredible open-source projects:
- [OpenCode](https://github.com/anomalyco/opencode) — the coding agent engine powering on-device sessions
- [OpenChamber](https://github.com/openchamber/openchamber) — the mobile-first web workspace UI
- [termux/proot](https://github.com/termux/proot) — rootless userspace Linux syscall translation on Android
- [Debian](https://www.debian.org/) & [Node.js](https://nodejs.org/) — the bundled guest runtime foundation

| Scope | Document |
| :--- | :--- |
| Original OpenVibe source, docs & scripts | [Apache License 2.0](LICENSE) |
| Name, logos & `ai.openvibe.android` identity | [TRADEMARKS.md](TRADEMARKS.md) |
| Bundled runtimes, libraries, fonts & GPL sources | [NOTICE](NOTICE) · [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) |
| Contributing, DCO (`Signed-off-by`) & SPDX headers | [CONTRIBUTING.md](CONTRIBUTING.md) · [AGENTS.md](AGENTS.md) |
| Vulnerability disclosure & community | [SECURITY.md](SECURITY.md) · [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md) |

<br>

<div align="center">

<a href="https://github.com/ManiTheFerfri/OpenVibe"><img src="https://shieldcn.dev/badge/GitHub-OpenVibe.svg?theme=amber&mode=dark&logo=github" alt="GitHub" /></a>
<a href="https://github.com/ManiTheFerfri/OpenVibe/stargazers"><img src="https://shieldcn.dev/github/stars/ManiTheFerfri/OpenVibe.svg?theme=amber&mode=dark" alt="Stars" /></a>
<a href="https://github.com/ManiTheFerfri/OpenVibe/releases"><img src="https://shieldcn.dev/badge/Releases-Latest.svg?theme=amber&mode=dark&logo=github" alt="Releases" /></a>
<a href="https://github.com/ManiTheFerfri/OpenVibe/issues"><img src="https://shieldcn.dev/badge/Issues-OpenVibe.svg?theme=amber&mode=dark&logo=github" alt="Issues" /></a>

</div>

<p align="center">
  <sub>Made with &nbsp;<sub><img src="https://api.iconify.design/lucide/heart.svg?color=%23F59E0B" width="14" height="14"></sub>&nbsp; by ManiTheFerfri</sub>
</p>
