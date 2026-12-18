#!/usr/bin/env bash
set -euo pipefail

# OpenVibe M04 Deterministic Dual-ABI Debian 13 (trixie) Rootfs Builder
# Builds rootfs-arm64-v8a.tar.zst and rootfs-x86_64.tar.zst + .meta into android/app/src/main/assets/runtime/

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
OVERLAY_DIR="${SCRIPT_DIR}/overlay"
ASSETS_BASE="${OPENVIBE_ASSETS_BASE:-${REPO_ROOT}/android/app/src}"
DEBIAN_MIRROR="${OPENVIBE_DEBIAN_MIRROR:-http://deb.debian.org/debian}"
CACHE_DIR="${OPENVIBE_ROOTFS_CACHE:-/mnt/d/Android/rootfs-cache}"
DOWNLOAD_DIR="${CACHE_DIR}/downloads"
WORK_DIR="${OPENVIBE_ROOTFS_WORK:-/tmp/openvibe-rootfs-work}"

OPENCODE_VERSION="2.5.1"
NODE_VERSION="24.24.0"
OPENCHAMBER_VERSION="2.10.2"
ROOTFS_SCHEMA_VERSION=2

mkdir -p "${DOWNLOAD_DIR}" "${WORK_DIR}"

fetch_if_missing() {
  local filename="$1"
  local url="$2"
  local dest="${DOWNLOAD_DIR}/${filename}"
  if [[ ! -s "${dest}" ]]; then
    echo "[fetch] Downloading ${filename} from ${url}..."
    curl -fsSL --retry 5 -o "${dest}.part" "${url}"
    mv "${dest}.part" "${dest}"
  fi
}

build_abi_rootfs() {
  local android_abi="$1"   # arm64-v8a | x86_64
  local deb_arch="$2"      # arm64     | amd64
  local upstream_arch="$3" # arm64     | x64

  echo "=========================================="
  echo "[rootfs] Building Debian 13 (trixie) for ${android_abi} (${deb_arch})"
  echo "=========================================="

  local opencode_tgz="opencode-linux-${upstream_arch}.tar.gz"
  local node_txz="node-v${NODE_VERSION}-linux-${upstream_arch}.tar.xz"
  fetch_if_missing "${opencode_tgz}" "https://github.com/anomalyco/opencode/releases/download/v${OPENCODE_VERSION}/${opencode_tgz}"
  fetch_if_missing "${node_txz}" "https://nodejs.org/dist/v${NODE_VERSION}/${node_txz}"

  local stage="${WORK_DIR}/rootfs-${android_abi}"
  rm -rf "${stage}"
  mkdir -p "${stage}"

  local include_pkgs="bash,dash,coreutils,findutils,grep,sed,gawk,diffutils,patch,git,openssh-client,curl,ca-certificates,ripgrep,fd-find,jq,sqlite3,tar,gzip,xz-utils,zstd,unzip,python3-minimal,python3-pip"

  local flavor_name="arm64"
  if [[ "${android_abi}" == "x86_64" ]]; then
    flavor_name="emulatorDev"
  fi
  local out_dir="${OPENVIBE_ASSETS_OUT:-${ASSETS_BASE}/${flavor_name}/assets/runtime}"
  mkdir -p "${out_dir}"

  mmdebstrap \
    --variant=minbase \
    --arch="${deb_arch}" \
    --components=main \
    --include="${include_pkgs}" \
    trixie "${stage}" "${DEBIAN_MIRROR}"

  # Strip docs, manpages, locales, apt caches, and logs
  rm -rf \
    "${stage}/usr/share/doc/"* \
    "${stage}/usr/share/man/"* \
    "${stage}/usr/share/info/"* \
    "${stage}/usr/share/locale/"* \
    "${stage}/var/lib/apt/lists/"* \
    "${stage}/var/cache/apt/"* \
    "${stage}/var/log/"* \
    "${stage}/etc/opencode" \
    "${stage}/usr/lib/systemd" \
    "${stage}/lib/systemd" \
    "${stage}/etc/systemd"

  # Ensure standard FHS & OpenVibe runtime directories exist
  mkdir -p \
    "${stage}/bin" "${stage}/etc" "${stage}/etc/openchamber" "${stage}/home/openvibe" "${stage}/lib" \
    "${stage}/opt/opencode/bin" "${stage}/opt/openvibe" "${stage}/opt/openvibe-shims/bin" \
    "${stage}/root/.local/share/opencode" "${stage}/root/.config/openchamber" "${stage}/root/projects-private" \
    "${stage}/run/openvibe-bridge" "${stage}/run/openvibe-config" "${stage}/run/openvibe-cred" \
    "${stage}/tmp" "${stage}/usr/local/bin" "${stage}/usr/local/lib" \
    "${stage}/var/cache/npm" "${stage}/workspace" "${stage}/dev" "${stage}/proc" "${stage}/sys"
  chmod 1777 "${stage}/tmp"
  chmod 0700 "${stage}/run/openvibe-bridge" "${stage}/run/openvibe-config" "${stage}/run/openvibe-cred"

  # Debian packages fd-find as /usr/bin/fdfind; expose /usr/bin/fd
  if [[ -e "${stage}/usr/bin/fdfind" && ! -e "${stage}/usr/bin/fd" ]]; then
    ln -sf fdfind "${stage}/usr/bin/fd"
  fi

  # Extract official OpenCode v2.5.1 binary (opencode-linux-arm64 / x64)
  tar -xzf "${DOWNLOAD_DIR}/${opencode_tgz}" -C "${stage}/opt/opencode/bin"
  chmod 0755 "${stage}/opt/opencode/bin/opencode"

  # Extract Node.js v24.24.0 LTS (strip headers & docs/manpages)
  local node_tmp="${WORK_DIR}/node-${android_abi}"
  rm -rf "${node_tmp}"
  mkdir -p "${node_tmp}"
  tar -xJf "${DOWNLOAD_DIR}/${node_txz}" -C "${node_tmp}" --strip-components=1
  cp -a "${node_tmp}/bin/." "${stage}/usr/local/bin/"
  cp -a "${node_tmp}/lib/." "${stage}/usr/local/lib/"
  rm -rf "${node_tmp}"
  chmod 0755 "${stage}/usr/local/bin/node"

  # Install @openchamber/web@${OPENCHAMBER_VERSION} offline for target ABI so mobile app needs zero runtime npm install.
  echo "[rootfs] Installing @openchamber/web@${OPENCHAMBER_VERSION} for linux-${upstream_arch}..."
  local host_npm
  host_npm="$(command -v npm || true)"
  if [[ -z "${host_npm}" ]]; then
    echo "ERROR: npm not found on host PATH (${PATH})" >&2
    exit 1
  fi
  PATH="$(dirname "${host_npm}"):/usr/local/bin:/usr/bin:/bin" "${host_npm}" install \
    -g --prefix "${stage}/usr/local" \
    --ignore-scripts \
    --os=linux \
    --cpu="${upstream_arch}" \
    --no-fund \
    --no-audit \
    "@openchamber/web@${OPENCHAMBER_VERSION}"

  # Trim source maps, unused voice addons, multi-arch prebuilds, and bun-pty so rootfs stays lean and single-ABI aligned.
  echo "[rootfs] Trimming @openchamber/web (${android_abi})..."
  local nm_dir="${stage}/usr/local/lib/node_modules"
  find "${nm_dir}" -type f -name '*.map' -delete
  rm -rf "${nm_dir}/@openchamber/web/node_modules/bun-pty"
  find "${nm_dir}" -type d \( -name 'sherpa-onnx-*' -o -name 'piper-phonemize-*' -o -name '7zip-bin' \) -prune -exec rm -rf {} +
  local keep_prebuild="linux-${upstream_arch}"
  while IFS= read -r -d '' prebuilds_dir; do
    for sub in "${prebuilds_dir}"/*; do
      [[ -e "${sub}" ]] || continue
      if [[ "$(basename "${sub}")" != "${keep_prebuild}" ]]; then
        rm -rf "${sub}"
      fi
    done
  done < <(find "${nm_dir}" -type d -name 'prebuilds' -print0)
  chmod 0755 "${nm_dir}/@openchamber/web/build/bin/cli.js"
  ln -sf "../lib/node_modules/@openchamber/web/build/bin/cli.js" "${stage}/usr/local/bin/openchamber"

  # Reject any wrong-arch ELF binary in stage (catch stray prebuilds early before compression)
  echo "[rootfs] Verifying ELF architectures (${android_abi})..."
  python3 - "${stage}" "${upstream_arch}" <<'PY'
import os, stat, struct, sys
stage, arch = sys.argv[1], sys.argv[2]
expected = 183 if arch == "arm64" else 62  # EM_AARCH64=183, EM_X86_64=62
bad = []
for root, dirs, files in os.walk(stage):
    dirs[:] = [d for d in dirs if d not in {"dev", "proc", "sys", "run"}]
    for f in files:
        p = os.path.join(root, f)
        try:
            st = os.lstat(p)
            if not stat.S_ISREG(st.st_mode) or st.st_size < 20:
                continue
            with open(p, "rb") as fp:
                hdr = fp.read(20)
            if len(hdr) >= 20 and hdr[:4] == b"\x7fELF":
                machine = struct.unpack("<H", hdr[18:20])[0]
                if machine != expected:
                    bad.append((os.path.relpath(p, stage), machine))
        except OSError:
            pass
if bad:
    print("ERROR: wrong-arch ELFs in rootfs:", bad, file=sys.stderr)
    sys.exit(1)
PY
  echo "[rootfs] Installing OpenVibe overlay..."

  # Install OpenVibe overlay (bridge, android-shim.cjs, OpenChamber policy, shims, npmrc, allowlist)
  cp -a "${OVERLAY_DIR}/." "${stage}/"
  chmod 0755 "${stage}/opt/opencode/bin/openvibe-opencode-bridge.mjs"
  chmod 0755 "${stage}/opt/openvibe-shims/git-credential-openvibe"
  chmod 0755 "${stage}/opt/openvibe-shims/bin/"*
  chmod 0644 \
    "${stage}/opt/openvibe/android-shim.cjs" \
    "${stage}/etc/openchamber/policy.json" \
    "${stage}/etc/npmrc" \
    "${stage}/etc/pip-openvibe-pure-allowlist.txt"

  # Configure Debian PEP 668 compatibility + default binary wheels policy
  printf "PIP_BREAK_SYSTEM_PACKAGES=1\nPIP_ONLY_BINARY=:all:\n" > "${stage}/etc/environment"
  printf "[global]\nbreak-system-packages = true\nonly-binary = :all:\n" > "${stage}/etc/pip.conf"

  # Gate check: verify /etc/opencode absent, 27 shims present, 0 compilers anywhere outside shims
  if [[ -e "${stage}/etc/opencode" ]]; then
    echo "ERROR: /etc/opencode MUST NOT exist in rootfs" >&2
    exit 1
  fi
  local shim_count
  shim_count=$(find "${stage}/opt/openvibe-shims/bin" -maxdepth 1 -type f | wc -l | tr -d ' ')
  if [[ "${shim_count}" != "27" ]]; then
    echo "ERROR: Expected exactly 27 exit-126 shims, found ${shim_count}" >&2
    exit 1
  fi
  for forbidden in gcc g++ cc clang clang++ rustc cargo javac make cmake mvn; do
    if [[ -e "${stage}/usr/bin/${forbidden}" || -e "${stage}/bin/${forbidden}" || -e "${stage}/usr/local/bin/${forbidden}" ]]; then
      echo "ERROR: Forbidden compiler/build binary found in rootfs: ${forbidden}" >&2
      exit 1
    fi
  done

  # PRoot bind-mounts host /dev at runtime; remove mmdebstrap device nodes so unprivileged tar extraction never needs CAP_MKNOD.
  find "${stage}/dev" "${stage}/proc" "${stage}/sys" -mindepth 1 -delete 2>/dev/null || true

  local uncompressed_bytes inode_count out_zst out_meta sha256_hex
  uncompressed_bytes=$(du -sb "${stage}" | awk '{print $1}')
  inode_count=$(find "${stage}" | wc -l | tr -d ' ')
  out_zst="${out_dir}/rootfs-${android_abi}.tar.zst"
  out_meta="${out_dir}/rootfs-${android_abi}.meta"

  echo "[pack] Creating ${out_zst} (uncompressed=${uncompressed_bytes} bytes, inodes=${inode_count})..."
  tar --numeric-owner --sort=name -C "${stage}" -cf - . \
    | zstd -19 --long=27 -T0 -f -o "${out_zst}.tmp"
  mv "${out_zst}.tmp" "${out_zst}"
  sha256_hex=$(sha256sum "${out_zst}" | awk '{print $1}')

  cat > "${out_meta}" <<EOF
{
  "rootfs_schema_version": ${ROOTFS_SCHEMA_VERSION},
  "abi": "${android_abi}",
  "opencode_bundled_version": "${OPENCODE_VERSION}",
  "node_bundled_version": "${NODE_VERSION}",
  "openchamber_bundled_version": "${OPENCHAMBER_VERSION}",
  "uncompressed_bytes": ${uncompressed_bytes},
  "inode_count": ${inode_count},
  "compressed_sha256_hex": "${sha256_hex}",
  "shim_count": ${shim_count}
}
EOF
  rm -rf "${stage}"
  echo "[done] Built ${out_zst} (sha256=${sha256_hex})"
}

TARGETS="${1:-all}"
case "${TARGETS}" in
  arm64|arm64-v8a)
    build_abi_rootfs "arm64-v8a" "arm64" "arm64"
    ;;
  x86_64|amd64)
    build_abi_rootfs "x86_64" "amd64" "x64"
    ;;
  all)
    build_abi_rootfs "arm64-v8a" "arm64" "arm64"
    build_abi_rootfs "x86_64" "amd64" "x64"
    ;;
  *)
    echo "Usage: $0 [arm64-v8a|x86_64|all]" >&2
    exit 1
    ;;
esac
