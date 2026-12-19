# OpenVibe

**OpenVibe** is an Android coding agent workspace powered by **OpenChamber Mobile** (`@openchamber/web@2.10.2`) and **OpenCode `v2.5.1`** running directly on-device inside a hardened **Debian 13 (`trixie`) PRoot** environment — with optional connections to remote OpenChamber servers.

---

## Key Capabilities

- **On-Device Engine (Default):** Bundles Debian 13 (`trixie`), Node.js `v24.24.0`, `@openchamber/web@2.10.2`, `node-pty`, and `opencode v2.5.1` completely offline in the APK (`arm64-v8a` / `x86_64`), requiring zero runtime `npm install`.
- **Pooled OpenChamber Mobile UI:** Renders OpenChamber's `/mobile.html` inside a hardware-accelerated, `MULTI_PROFILE`-isolated Android `WebView` with smooth IME handling, keyboard `image/*` paste support, file upload/download bridging, and instant tab switching back to the native Control Room.
- **Direct Phone Storage + Custom Folders:**
  - Uses Android **All Files Access** (`MANAGE_EXTERNAL_STORAGE`) to work directly inside `/storage/emulated/0/OpenVibe/projects` by default.
  - Pick **any folder on your device** via Android's folder picker (`OpenDocumentTree`), resolved cleanly to its real POSIX path and bind-mounted directly into PRoot with FUSE-safe Git configuration (`fileMode = false`, `symlinks = false`, `createObject = rename`).
  - Also includes `~/projects-private` inside guest storage for POSIX/symlink-heavy repositories.
- **Remote Chambers in Settings:** Add, edit, and switch between the local on-device engine and remote OpenChamber workstations (with credentials protected in Android Keystore via AES-256-GCM and cookie isolation per target).
- **Security & Runtime Hardening:**
  - Zero microphone/voice permissions (`RECORD_AUDIO` / `MODIFY_AUDIO_SETTINGS` / `FOREGROUND_SERVICE_MICROPHONE` stripped).
  - Non-loopback cleartext HTTP disabled via `network_security_config.xml`.
  - Android Keystore vault (`EncryptedCredentialsVault`) + Zone-1 loopback resilience & Git credential proxies (`HostResilienceInterceptor`, `HostGitHttpProxy`, `HostCredentialHelperServer`).
  - Read-only `/run/openvibe-config` (`-EROFS`), kernel `>= 3.18` compatibility with automatic `PROOT_NO_SECCOMP=1` (`SIGSYS`) fallback cached per device fingerprint & rootfs digest, and 16-KB ELF page-size alignment verification.
  - Autonomous self-updater (`:updater`) verified via detached ECDSA P-256 (`SHA256withECDSA`) release manifests.

---

## Architecture Overview

```text
Android Control Room (Jetpack Compose: HomeScreen / SettingsScreen / EdgeHandle)
  ├── Local OpenVibe Engine (Default)
  │     ├── DirectPhoneStorageManager (/storage/emulated/0/OpenVibe/projects or chosen folder)
  │     ├── AssetRootfsVerifyAndExtractor + ProotSeccompSelfTester (Debian 13 + OpenChamber + OpenCode)
  │     ├── OpenChamberServerManager (PRoot + android-shim.cjs + node @openchamber/web serve)
  │     └── Zone-1 Proxies (HostResilienceInterceptor, HostGitHttpProxy, HostCredentialHelperServer)
  └── Pooled OpenChamberWebViewPool (androidx.webkit MULTI_PROFILE)
        ├── "openvibe-local"  -> http://127.0.0.1:<port>/mobile.html
        └── "openvibe-remote-<id>" -> Remote OpenChamber server (AES-256-GCM Keystore creds)
```

---

## Multi-Module Layout

| Module | Purpose |
|---|---|
| `android/app` | Control Room UI, pooled `OpenChamberWebView`, `OpenVibeEngineCoordinator`, foreground lifecycle |
| `android/core` | Preferences DataStore, Keystore AES-256-GCM vault, `RemoteChamberStore`, Room database, atomic I/O |
| `android/engine` | Rootfs verifier/extractor, PRoot seccomp self-tester, `OpenChamberServerManager`, Foreground Service |
| `android/workspace` | `DirectPhoneStorageManager` (All Files Access + POSIX folder resolver) & workspace lock/sync engines |
| `android/resilience` | Host API interceptor proxy, Git HTTPS proxy, SSH/Git credential helper, system prompt guardrails |
| `android/recovery` | Process-death crash forensics and interrupted turn recovery |
| `android/updater` | Resumable updater with ECDSA P-256 manifest verification and PackageInstaller orchestration |
| `android/server`, `feature/*`, `devtools` | Upstream OpenCode v2.5.1 API client, wire models, and shared theme/feature primitives |
| `rootfs-builder` | Reproducible Debian 13 + `@openchamber/web` rootfs builder and 16-KB ELF verifier |

---

## Building from Source

### Prerequisites
- Linux or WSL 2 (Debian/Ubuntu) with `mmdebstrap`, `qemu-user-static`, `binfmt-support`, `zstd`, and Node.js `24+` (only needed when rebuilding rootfs archives).
- Android SDK (Compile SDK 37 / Build Tools 37.0.0), Android NDK `28.2.13676358`, and JDK 17.

### 1. Build Bundled Rootfs Archives
From WSL 2 / Linux:
```bash
./rootfs-builder/build_rootfs.sh all
```
This outputs deterministic rootfs assets (git-ignored `*.tar.zst` + tracked `.meta` manifests):
- `android/app/src/arm64/assets/runtime/rootfs-arm64-v8a.{tar.zst,meta}`
- `android/app/src/emulatorDev/assets/runtime/rootfs-x86_64.{tar.zst,meta}`

### 2. Run Unit Tests, Lint & Verification Gates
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

### 3. Build & Verify APKs
```bash
cd android
./gradlew :app:assembleArm64Release :app:assembleEmulatorDevDebug :app:verify16KbElfAlignment
```

To sign the release APK locally with your keystore:
```bash
export OPENVIBE_KEYSTORE_PATH=/path/to/release.jks
export OPENVIBE_KEYSTORE_PASSWORD=...
export OPENVIBE_KEY_ALIAS=...
export OPENVIBE_KEY_PASSWORD=...
cd android
./gradlew :app:assembleArm64Release
```

---

## GitHub Actions Setup (CI & Releases)

- **CI (`.github/workflows/ci.yml`):** Enforces commit version-bump checks (`OPENVIBE_VERSION_CODE` + `OPENVIBE_VERSION_NAME` in `android/gradle.properties`), `:verifyNoDeclaredStubs`, module unit tests, Android Lint, `androidTest` compilation, cached rootfs builds, APK assembly, and `:app:verify16KbElfAlignment`.
- **Release (`.github/workflows/release.yml`):** Configure these repository secrets to publish signed APKs and ECDSA P-256 update manifests:
  - `OPENVIBE_KEYSTORE_BASE64`, `OPENVIBE_KEYSTORE_PASSWORD`, `OPENVIBE_KEY_ALIAS`, `OPENVIBE_KEY_PASSWORD`
  - `OPENVIBE_RELEASE_ECDSA_P256_PRIVKEY`

---

## Release Signing & Verification

Every official GitHub Release publishes:
- `openvibe-<version>-arm64-v8a.apk` and `openvibe-<version>-x86_64.apk`
- `manifest.json` and detached ECDSA P-256 signature `manifest.json.sig`
- `openvibe-<version>-sbom.cdx.json` (CycloneDX 1.5 JSON software bill of materials)
- `SHA256SUMS.txt`

Verify downloaded artifacts before installing:

```bash
# 1. Verify file integrity
sha256sum -c SHA256SUMS.txt

# 2. Verify APK Signature Scheme v2
apksigner verify --verbose --print-certs openvibe-<version>-arm64-v8a.apk

# 3. Verify manifest.json.sig against the pinned ECDSA P-256 public key
printf '%s' 'MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEruiMbZ1Z0Rar8ty3+85krZlO3DfzN8VDxCXNjwbbzdb7E9HBMv96fn/nvuRXqqmu++GTcZF4H5TNN/orr26T3w==' \
  | base64 -d > openvibe_release_pub.der
openssl dgst -sha256 -verify openvibe_release_pub.der -keyform DER \
  -signature manifest.json.sig manifest.json
```

---

## License & Governance

| Scope | Policy / License |
|---|---|
| Original OpenVibe source code (`ai.openvibe.*`, `rootfs-builder/` scripts & patches) | [Apache License 2.0](LICENSE) (includes explicit patent grant) |
| Documentation & original project configuration/templates | [Apache License 2.0](LICENSE) |
| Project name, logos, and `ai.openvibe.android` app identity | [TRADEMARKS.md](TRADEMARKS.md) |
| Bundled third-party runtimes, binaries, Debian packages, fonts & libraries | [NOTICE](NOTICE), [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md) & release `openvibe-<version>-sbom.cdx.json` + `openvibe-<version>-gpl-sources.tar.gz` |
| Contributions, DCO (`Signed-off-by`) & SPDX headers | [CONTRIBUTING.md](CONTRIBUTING.md) |
| Vulnerability disclosure | [SECURITY.md](SECURITY.md) |
| Community standards | [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md) |
