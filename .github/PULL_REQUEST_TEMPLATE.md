## Summary

<!-- Briefly describe what this PR fixes or adds and why. -->

## Changes

-
-

## Verification Checklist

- [ ] Incremented `OPENVIBE_VERSION_CODE` (+1) and `OPENVIBE_VERSION_NAME` in `android/gradle.properties` (required for changes > 5 lines)
- [ ] Passed `./gradlew :verifyNoDeclaredStubs` (`0 @DeclaredStub` annotations in `src/main`)
- [ ] Passed affected module unit tests and Android Lint (`:app:lintArm64Release`, `:app:lintEmulatorDevDebug`)
- [ ] Preserved manifest security rules (zero mic/voice/LAN permissions, non-loopback cleartext blocked)
- [ ] Tested on live Android emulator / device (attach screenshots or test output for UI/runtime changes)
