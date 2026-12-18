# Contributing to OpenVibe

Thank you for helping improve OpenVibe! Please review our architecture principles and engineering checks before opening a pull request.

## Development Workflow

1. Fork or branch off `main` with focused, well-tested changes.
2. Any change touching more than **5 lines** outside `android/gradle.properties` MUST increment:
   - `OPENVIBE_VERSION_CODE` (`+1`) in `android/gradle.properties`
   - Patch version of `OPENVIBE_VERSION_NAME` in `android/gradle.properties`
3. Keep all stub checks strictly clean (`0` `@DeclaredStub` annotations in `src/main` across every Gradle module).
4. Never introduce microphone/voice permissions (`RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, `FOREGROUND_SERVICE_MICROPHONE`), external LAN discovery (`ACCESS_LOCAL_NETWORK`), Firebase Cloud Messaging, or unverified `LD_PRELOAD` / `/proc/net/tcp*` reads.
5. Maintain `16 KB` (`0x4000`) ELF alignment on all native `.so` binaries and `arm64-v8a` guest rootfs ELFs.

## Verification Commands

### Rebuild Bundled Debian + `@openchamber/web` Rootfs (Linux / WSL 2)
```bash
./rootfs-builder/build_rootfs.sh all
python3 ./rootfs-builder/verify_elf_and_doc01.py --rootfs-dir android/app/src --guardrails android/app/src/main/assets/guardrails/OPENVIBE_RUNTIME_RULES.md --require-arm64-rootfs
```

### Run Gradle Policy, Unit Tests, and Lint
```bash
cd android
./gradlew :verifyNoDeclaredStubs \
  :core:testDebugUnitTest \
  :server:testDebugUnitTest \
  :workspace:testDebugUnitTest \
  :engine:testDebugUnitTest \
  :resilience:testDebugUnitTest \
  :recovery:testDebugUnitTest \
  :updater:testDebugUnitTest \
  :app:testEmulatorDevDebugUnitTest \
  :app:lintEmulatorDevDebug \
  :app:lintArm64Release
```

### Build APKs & Run 16-KB ELF Gate
```bash
cd android
./gradlew :app:assembleArm64Release :app:assembleEmulatorDevRelease :app:assembleEmulatorDevDebug :app:verify16KbElfAlignment
```

## Architecture Notes

- **Supported Device Architectures:** `arm64-v8a` (64-bit ARM devices) and `x86_64` (64-bit tablets, Chromebooks, and emulators). 32-bit `armeabi-v7a` is unsupported because OpenCode `v2.5.1` (Bun runtime) and Node.js `v24` require 64-bit Linux environments.
- **UI & Engine Separation:** Keep business logic, credential vaulting, storage binding, and process management inside `:core`, `:workspace`, `:engine`, `:resilience`, `:recovery`, and `:updater`, keeping Compose UI lean and responsive.
