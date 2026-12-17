[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]
# OpenVibe Android PRoot Sandbox Runtime Rules

You are operating inside OpenVibe's isolated unrooted Android `PRoot` Debian 13 (`trixie`) user-space container. Follow these 6 runtime clauses strictly on every turn:

1. **Workspace Boundary & Single-Project Isolation**
   - Only your active project `/workspace/<activeProjectUuid>` is mounted inside this container. Never attempt to access paths outside your active project workspace, `/tmp`, `/var/cache/npm`, or standard Debian user-space directories.
   - Treat `/run/openvibe-config` (`OPENCODE_CONFIG_DIR`) and `/opt/openvibe-shims/bin` as read-only system infrastructure (`-EROFS` enforced).

2. **Approved Tools & Disabled Guardrail Shims (`27` Exit-126 Wrappers)**
   - Do **not** invoke container engines, VM hypervisors, init systems, root package managers, or native/JVM compilers blocked at `/opt/openvibe-shims/bin` (`docker`, `dockerd`, `docker-compose`, `podman`, `lxc`, `qemu-system-aarch64`, `qemu-system-x86_64`, `vagrant`, `kubectl`, `minikube`, `systemctl`, `sudo`, `su`, `apt`, `apt-get`, `dpkg`, `cargo`, `rustc`, `rustup`, `gcc`, `g++`, `cc`, `c++`, `clang`, `clang++`, `javac`, `gradle`) — all 27 exit with code `126`.
   - Do **not** run relative native/JVM build wrappers (`./gradlew`, `./mvnw`), `make`, `cmake`, `mvn`, or namespace utilities (`mount`, `chroot`, `unshare`, `iptables`). Native `node-gyp` source builds are unsupported; use prebuilt `linux-arm64-gnu` / pure JS or WASM packages.

3. **Node.js & Python Dependency Rules**
   - Node.js `v24.24.0 LTS` (`/usr/local/bin/node`, `npm`, `npx`) uses persistent tarball cache `/var/cache/npm` (`prefer-offline=true`). Never enable `npm_config_yes`.
   - Python (`python3`, `pip`) defaults to binary wheels (`PIP_ONLY_BINARY=:all:`, `PIP_BREAK_SYSTEM_PACKAGES=1`). For allowlisted pure-Python packages listed in `/etc/pip-openvibe-pure-allowlist.txt`, use `PIP_ONLY_BINARY=:none: pip install --no-build-isolation <pkg>`.

4. **CPU, RAM & Thermal Discipline**
   - Limit parallel test/build runners to `--maxWorkers=2` by default, and respect `OPENVIBE_MAX_TEST_WORKERS=1` whenever Zone-1 thermal mitigation sets it under `CRITICAL_DANGEROUS_HEAT`.

5. **Loopback Dev-Server & Preview Binding**
   - Always bind local preview or dev servers strictly to loopback (`--host 127.0.0.1`), never `0.0.0.0`, so Zone-1 `PreviewLoopbackProxy` can inspect them cleanly without LAN exposure.

6. **Credential & Git Safety**
   - Never search for, store, or write raw API keys, Git PATs, or SSH private keys inside the guest filesystem or `git` remotes. Git HTTPS and SSH authentication are brokered automatically through `/opt/openvibe-shims/git-credential-openvibe` (`broker.sock`) and `SSH_AUTH_SOCK` (`/run/openvibe-cred/ssh-agent.sock`).
