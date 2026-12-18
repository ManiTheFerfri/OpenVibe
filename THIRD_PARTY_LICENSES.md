# Third-Party Licenses & Redistribution Inventory

OpenVibe's original code is licensed under the [Apache License 2.0](LICENSE) (with an explicit patent grant). This document inventories the major third-party runtimes, native binaries, assets, and libraries bundled with or linked into OpenVibe, along with their verified licenses and source locations.

> **Automated SBOM:** Each official GitHub Release attaches a generated CycloneDX 1.5 JSON SBOM (`openvibe-<version>-sbom.cdx.json`) derived directly from `android/gradle/libs.versions.toml`, bundled `rootfs-*.meta` manifests, and `rootfs-builder/build_rootfs.sh`.

---

## 1. Bundled Native & Guest Runtime Components

Defined in [rootfs-builder/build_rootfs.sh](rootfs-builder/build_rootfs.sh) and [rootfs-builder/build_proot_ndk.py](rootfs-builder/build_proot_ndk.py):

| Component | Version / Pin | License | Upstream / Source & Notes |
|---|---|---|---|
| **PRoot** (`libproot.so`, `libproot_loader.so`) | `termux/proot v5.1.107.105` (`3135229`) | `GPL-2.0-or-later` | [termux/proot](https://github.com/termux/proot). Built with local patches in [rootfs-builder/native/proot-patches/](rootfs-builder/native/proot-patches/) (`0001-16kb-loader-and-ndk-cross-build.patch`, `0002-erofs-ro-config-guard.patch`). |
| **talloc** (statically linked into `libproot.so`) | `2.4.3` | `LGPL-3.0-or-later` | [Samba talloc](https://talloc.samba.org/). Combined under GPL-3.0-compatible terms permitted by PRoot's "or any later version" clause. |
| **OpenCode** | `2.5.1` | `MIT` | [anomalyco/opencode](https://github.com/anomalyco/opencode). Precompiled Linux binary (`arm64` / `x64`). |
| **OpenChamber Web** (`@openchamber/web`) | `2.10.2` | `MIT` | [openchamber/openchamber](https://github.com/openchamber/openchamber). Installed with transitive npm dependencies during rootfs build. |
| **Node.js** | `24.24.0` | `MIT` | [nodejs/node](https://github.com/nodejs/node). Includes upstream bundled components listed in Node.js's `LICENSE` file. |
| **Debian 13 (`trixie`) minbase packages** | Suite `trixie` (`deb.debian.org/debian`) | Various (`GPL`, `LGPL`, `MIT`, `BSD`, `Apache-2.0`, etc.) | Package set in `build_rootfs.sh`: `bash`, `dash`, `coreutils`, `findutils`, `grep`, `sed`, `gawk`, `diffutils`, `patch`, `git`, `openssh-client`, `curl`, `ca-certificates`, `ripgrep`, `fd-find`, `jq`, `sqlite3`, `tar`, `gzip`, `xz-utils`, `zstd`, `unzip`, `python3-minimal`, `python3-pip`, plus transitive dependencies. |

### Corresponding Source Notice (`GPL` / `LGPL`)
- **PRoot & Patches:** The pinned upstream revision (`termux/proot` commit `3135229`) and OpenVibe's exact modifications (`rootfs-builder/native/proot-patches/`) plus build script (`rootfs-builder/build_proot_ndk.py`) are published in this repository.
- **Debian Rootfs Copyrights:** `build_rootfs.sh` currently strips `/usr/share/doc/` (including `/usr/share/doc/*/copyright`) to minimize APK size. Upstream sources for every Debian `trixie` package remain available from `https://sources.debian.org/` and `deb.debian.org/debian`. If you redistribute binaries in a setting requiring embedded package copyright texts, modify `build_rootfs.sh` to retain `/usr/share/doc/*/copyright`.

---

## 2. Upstream Fork & Bundled Fonts / Web Assets

| Component | Version | License | License File in Repo |
|---|---|---|---|
| **OpenCode Mobile** (base Android scaffold) | Upstream fork | `MIT` | [anomalyco/opencode-mobile](https://github.com/anomalyco/opencode-mobile) |
| **Inter** (font) | Bundled | `OFL-1.1` | [Inter-OFL.txt](android/core/src/main/assets/licenses/Inter-OFL.txt) |
| **OpenMono** (font) | Bundled | `OFL-1.1` | [OpenMono-OFL.txt](android/core/src/main/assets/licenses/OpenMono-OFL.txt) |
| **Pele** (Mermaid renderer) | `1.7.0` | `MIT` | [LICENSE-pele.txt](android/feature/media/src/main/assets/mermaid/LICENSE-pele.txt) |
| **Lucide Icons** (`rotate-ccw` reset icon) | `1.14.0` | `ISC` | [LICENSE-pele.txt](android/feature/media/src/main/assets/mermaid/LICENSE-pele.txt) |

---

## 3. Major Android & Build Dependencies

Pinned in [android/gradle/libs.versions.toml](android/gradle/libs.versions.toml):

| Library / Family | Version | License |
|---|---|---|
| Kotlin, `kotlinx-coroutines`, `kotlinx-serialization`, `kotlinx-collections-immutable` | `2.4.21` / `1.11.0` / `1.12.0` / `0.5.2` | `Apache-2.0` |
| AndroidX (`core`, `activity`, `fragment`, `lifecycle`, `navigation3`, `datastore`, `work`, `webkit`, `browser`, `room`, `sqlite-bundled`, `camerax`, `media3`, `glance`, `splashscreen`, `profileinstaller`) | See `libs.versions.toml` | `Apache-2.0` |
| Jetpack Compose BOM & Material 3 Adaptive | `2026.11.01` / `1.3.0` | `Apache-2.0` |
| OkHttp (`okhttp`, `okhttp-sse`, `mockwebserver`) | `5.5.1` | `Apache-2.0` |
| Coil 3 (`coil-compose`, `network-okhttp`, `svg`, `gif`) | `3.6.3` | `Apache-2.0` |
| ZXing Core (`com.google.zxing:core`) | `3.5.4` | `Apache-2.0` |
| Apache Commons Compress | `1.28.0` | `Apache-2.0` |
| Stream WebRTC Android (`io.getstream:stream-webrtc-android`) | `1.3.10` | `Apache-2.0` |
| `zstd-jni` (`com.github.luben:zstd-jni`) | `1.6.0-2` | `BSD-2-Clause` |
| `jlatexmath-android` (`ru.noties:jlatexmath-android`) | `0.2.0` | `GPL-2.0-or-later WITH Classpath-exception-2.0` |
| Robolectric (test only) | `4.18.1` | `MIT` |
| Turbine (test only) | `1.2.1` | `Apache-2.0` |
| JUnit 4 (test only) | `4.13.2` | `EPL-1.0` |
