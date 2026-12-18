# Security Policy

## Supported Versions

Only the latest release on `main` receives security fixes and signed update manifests.

## Security Architecture Highlights

- **On-Device Sandbox & Isolation:**
  - `OpenCode` and `@openchamber/web` execute inside an isolated `libproot.so` Debian userland (`/run/openvibe-config` read-only via `-EROFS` kernel enforcement) with a cleared `/usr/bin/env -i` environment.
  - Per-boot `256`-bit `OPENCHAMBER_UI_PASSWORD` prevents unauthorized local apps on loopback from accessing the local daemon.
  - `androidx.webkit` `MULTI_PROFILE` isolates cookies and DOM storage between the local chamber (`openvibe-local`) and each configured remote chamber (`openvibe-remote-*`).
- **Keystore & Secrets Handling:**
  - API keys, Git Personal Access Tokens, SSH keys, and remote chamber passwords are stored exclusively inside AES-256-GCM encrypted storage backed by Android Keystore (`EncryptedCredentialsVault`).
  - Upstream AI API calls and Git HTTPS credentials are mediated by host-side loopback proxies (`HostResilienceInterceptor` and `HostGitHttpProxy`) rather than writing raw credentials into guest environment variables or disk files.
- **Network & Privacy Hardening:**
  - `network_security_config.xml` blocks cleartext non-loopback HTTP globally while allowing loopback (`127.0.0.1`, `localhost`, `::1`).
  - Microphone, voice call, local network scan, and cloud push messaging permissions are permanently stripped from the merged Android manifest.
- **Signed Autonomous Updates:**
  - Self-update manifests require valid detached **ECDSA P-256 (`SHA256withECDSA`)** signatures, monotonic `version_code` and `rootfs_schema_version` checks, exact SHA-256 payload verification, and X.509 APK signer continuity checks before `PackageInstaller` commits an update. See [Release Signing & Verification](README.md#release-signing--verification) for manual verification commands.

## Reporting a Vulnerability

Please do **not** open a public GitHub issue for security vulnerabilities.
Instead, use **GitHub Security Advisories** ("Report a vulnerability" under the repository's **Security** tab) with:
- Affected OpenVibe version and commit/release tag
- Android version and device/kernel details
- Clear reproduction steps or proof-of-concept
- Potential impact assessment

You will receive an acknowledgment and remediation timeline as soon as possible.
