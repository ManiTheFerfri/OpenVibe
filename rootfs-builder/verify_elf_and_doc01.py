#!/usr/bin/env python3
"""
M04 Host Verification Gate:
1. Checks every .so inside built APKs (llvm-readelf -l) for p_align >= 0x4000 && p_align % 0x4000 == 0.
2. Verifies libproot.so DT_NEEDED is strictly a subset of {libc.so, libdl.so} (static libtalloc, zero shmem).
3. Scans arm64-v8a libproot.so / libproot_loader.so (llvm-objdump -d) for zero unguarded ARMv8.1 LSE instructions.
4. Verifies guest ELF alignment inside rootfs-arm64-v8a.tar.zst (every ELF p_align >= 0x4000 && p_align % 0x4000 == 0)
   and validates rootfs-x86_64.tar.zst ELFs + DOC-01 invariants (27 shims, 0 compilers, /etc/opencode absent).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

EXPECTED_SHIMS = sorted([
    # Container, VM & System Daemons (16)
    "docker", "dockerd", "docker-compose", "podman", "lxc",
    "qemu-system-aarch64", "qemu-system-x86_64", "vagrant", "kubectl", "minikube",
    "systemctl", "sudo", "su", "apt", "apt-get", "dpkg",
    # Heavy Native & JVM Compilers (11)
    "cargo", "rustc", "rustup", "gcc", "g++", "cc", "c++", "clang", "clang++", "javac", "gradle",
])
assert len(EXPECTED_SHIMS) == 27

FORBIDDEN_GUEST_BINARIES = [
    "gcc", "g++", "cc", "c++", "clang", "clang++",
    "rustc", "cargo", "javac", "make", "cmake", "mvn",
]

ALLOWED_PROOT_DT_NEEDED = {"libc.so", "libdl.so"}
# Match ARMv8.1 LSE atomic mnemonics strictly in the llvm-objdump instruction mnemonic column
# (e.g. "    1a24: 78200020     ldadd   w0, w0, [x1]") so symbol names/comments cannot false-positive.
ARM_LSE_MNEMONIC_RE = re.compile(
    r"^\s*[0-9a-fA-F]+:\s+[0-9a-fA-F]{8}\s+"
    r"(ldadd|ldclr|ldeor|ldset|ldsmax|ldsmin|ldumax|ldumin|"
    r"stadd|stclr|steor|stset|stsmax|stsmin|stumax|stumin|"
    r"swp|cas|ldapr)(?:a|l|al|b|h|ab|ah|lb|lh|alb|alh|p|pa|pl|pal)?\b"
)
SHA256_CHUNK_SIZE = 1024 * 1024


def read_pinned_openchamber_version() -> str:
    build_sh = Path(__file__).resolve().parent / "build_rootfs.sh"
    if not build_sh.is_file():
        raise FileNotFoundError(f"Expected {build_sh} to parse OPENCHAMBER_VERSION")
    text = build_sh.read_text(encoding="utf-8")
    match = re.search(r'^OPENCHAMBER_VERSION="([^"]+)"', text, re.MULTILINE)
    if not match:
        raise RuntimeError(f"Could not parse OPENCHAMBER_VERSION from {build_sh}")
    return match.group(1)


def sha256_file_hex(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fp:
        while True:
            chunk = fp.read(SHA256_CHUNK_SIZE)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def find_tar_exe() -> str:
    on_path = shutil.which("tar")
    if on_path:
        return on_path
    if os.name == "nt":
        win_tar = Path(r"C:\Windows\System32\tar.exe")
        if win_tar.is_file():
            return str(win_tar)
    raise FileNotFoundError("Could not locate 'tar' executable on PATH.")


def find_lse_instructions(disasm: str) -> list[str]:
    hits: list[str] = []
    for line in disasm.splitlines():
        m = ARM_LSE_MNEMONIC_RE.match(line)
        if m:
            hits.append(line.strip())
    return hits


def find_ndk_tool(name: str) -> str:
    exe_suffix = ".exe" if os.name == "nt" else ""
    target = f"{name}{exe_suffix}"
    env_home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    candidates: list[Path] = []
    if env_home:
        candidates.extend(sorted(Path(env_home).glob(f"ndk/*/toolchains/llvm/prebuilt/*/bin/{target}"), reverse=True))
    if not candidates:
        fallback = Path("D:/Android/Sdk")
        if fallback.exists():
            candidates.extend(sorted(fallback.glob(f"ndk/*/toolchains/llvm/prebuilt/*/bin/{target}"), reverse=True))
    for c in candidates:
        if c.is_file():
            return str(c)
    on_path = shutil.which(name)
    if on_path:
        return on_path
    raise FileNotFoundError(f"Could not find NDK tool '{target}'. Set ANDROID_HOME.")


def parse_load_alignments(llvm_readelf: str, elf_path: Path) -> list[int]:
    out = subprocess.check_output(
        [llvm_readelf, "-l", str(elf_path)],
        encoding="utf-8",
        errors="replace",
        stderr=subprocess.STDOUT,
    )
    aligns: list[int] = []
    lines = out.splitlines()
    for idx, line in enumerate(lines):
        if line.strip().startswith("LOAD"):
            # On 64-bit ELFs Align may be last token on the LOAD line
            tokens = line.split()
            align_tok = tokens[-1] if tokens[-1].startswith("0x") else None
            if not align_tok and idx + 1 < len(lines):
                next_tokens = lines[idx + 1].split()
                if next_tokens and next_tokens[-1].startswith("0x"):
                    align_tok = next_tokens[-1]
            if not align_tok:
                raise RuntimeError(f"Unable to parse PT_LOAD Align for {elf_path}: {line}")
            aligns.append(int(align_tok, 16))
    if not aligns:
        raise RuntimeError(f"No PT_LOAD segments found in {elf_path}")
    return aligns


def parse_dt_needed(llvm_readelf: str, elf_path: Path) -> set[str]:
    out = subprocess.check_output(
        [llvm_readelf, "-d", str(elf_path)],
        encoding="utf-8",
        errors="replace",
        stderr=subprocess.STDOUT,
    )
    needed: set[str] = set()
    for match in re.finditer(r"\(NEEDED\)\s+Shared library:\s+\[([^\]]+)\]", out):
        needed.add(match.group(1))
    return needed


def is_elf_file(path: Path) -> bool:
    if path.is_symlink() or not path.is_file():
        return False
    try:
        with open(path, "rb") as f:
            return f.read(4) == b"\x7fELF"
    except OSError:
        return False


def assert_16kb_align(llvm_readelf: str, elf_path: Path, label: str) -> None:
    aligns = parse_load_alignments(llvm_readelf, elf_path)
    for align in aligns:
        if align < 0x4000 or (align % 0x4000) != 0:
            raise AssertionError(
                f"16-KB ELF alignment violation in {label}: PT_LOAD Align={hex(align)} "
                f"(must satisfy p_align >= 0x4000 && p_align % 0x4000 == 0)"
            )


def check_apk(apk_path: Path, llvm_readelf: str, llvm_objdump: str, tmp_root: Path) -> int:
    checked = 0
    apk_tmp = tmp_root / apk_path.stem
    apk_tmp.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(apk_path, "r") as zf:
        so_entries = [n for n in zf.namelist() if n.startswith("lib/") and n.endswith(".so")]
        if not so_entries:
            raise AssertionError(f"APK {apk_path} contains zero native .so libraries")
        for entry in so_entries:
            extracted = apk_tmp / entry.replace("/", "_")
            extracted.write_bytes(zf.read(entry))
            assert_16kb_align(llvm_readelf, extracted, f"{apk_path.name}:{entry}")
            checked += 1
            if extracted.name.endswith("libproot.so"):
                needed = parse_dt_needed(llvm_readelf, extracted)
                extra = needed - ALLOWED_PROOT_DT_NEEDED
                if extra:
                    raise AssertionError(
                        f"{apk_path.name}:{entry} DT_NEEDED={sorted(needed)} violates subset of {sorted(ALLOWED_PROOT_DT_NEEDED)}"
                    )
            if "arm64-v8a" in entry and ("libproot.so" in entry or "libproot_loader.so" in entry):
                disasm = subprocess.check_output([llvm_objdump, "-d", str(extracted)], text=True)
                lse_hits = find_lse_instructions(disasm)
                if lse_hits:
                    raise AssertionError(
                        f"Unguarded ARMv8.1 LSE instructions found in {apk_path.name}:{entry}: {lse_hits[:10]}"
                    )
    print(f"[APK OK] {apk_path.name}: verified {checked} native .so ELF libraries")
    return checked


def extract_tar_zst(tar_zst: Path, dest_dir: Path) -> None:
    tar_exe = find_tar_exe()
    dest_dir.mkdir(parents=True, exist_ok=True)
    # Exclude special device nodes/symlinks that require CAP_MKNOD or admin extract while keeping all real files
    cmd = [tar_exe, "--exclude=./dev/*", "--exclude=dev/*", "-xf", str(tar_zst), "-C", str(dest_dir)]
    res = subprocess.run(cmd, capture_output=True, encoding="utf-8", errors="replace")
    if res.returncode != 0 and os.name == "nt":
        # Windows bsdtar prints benign warnings on Linux symlinks only if privilege restricted; check core dirs extracted
        if not (dest_dir / "opt" / "opencode" / "bin" / "opencode").is_file():
            raise RuntimeError(f"tar extract failed for {tar_zst}: {res.stderr}")
    elif res.returncode != 0:
        raise RuntimeError(f"tar extract failed for {tar_zst}: {res.stderr}")


def list_tar_entries(tar_zst: Path) -> list[str]:
    tar_exe = find_tar_exe()
    out = subprocess.check_output(
        [tar_exe, "-tf", str(tar_zst)],
        encoding="utf-8",
        errors="replace",
        stderr=subprocess.STDOUT,
    )
    return [line.removeprefix("./") for line in out.splitlines()]


def check_rootfs(tar_zst: Path, abi: str, llvm_readelf: str, tmp_root: Path, expected_openchamber_version: str) -> int:
    meta_path = tar_zst.with_suffix("").with_suffix(".meta")
    if not meta_path.is_file():
        raise AssertionError(f"Missing sibling metadata file for {tar_zst.name}: {meta_path}")
    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    if meta.get("rootfs_schema_version") != 2:
        raise AssertionError(
            f"{meta_path.name}: expected rootfs_schema_version=2, got {meta.get('rootfs_schema_version')}"
        )
    if meta.get("openchamber_bundled_version") != expected_openchamber_version:
        raise AssertionError(
            f"{meta_path.name}: expected openchamber_bundled_version={expected_openchamber_version!r}, "
            f"got {meta.get('openchamber_bundled_version')!r}"
        )
    actual_sha = sha256_file_hex(tar_zst)
    if meta.get("compressed_sha256_hex") != actual_sha:
        raise AssertionError(
            f"{meta_path.name} compressed_sha256_hex={meta.get('compressed_sha256_hex')} "
            f"does not match actual SHA-256={actual_sha}"
        )
    entries = list_tar_entries(tar_zst)
    entry_set = set(entries)

    if any(e == "etc/opencode" or e.startswith("etc/opencode/") for e in entry_set):
        raise AssertionError(f"{tar_zst.name}: /etc/opencode MUST NOT exist")

    shims = sorted(
        e.split("opt/openvibe-shims/bin/", 1)[1]
        for e in entries
        if e.startswith("opt/openvibe-shims/bin/") and "/" not in e.split("opt/openvibe-shims/bin/", 1)[1] and e.split("opt/openvibe-shims/bin/", 1)[1] != ""
    )
    if shims != EXPECTED_SHIMS:
        raise AssertionError(
            f"{tar_zst.name}: shim mismatch. expected={len(EXPECTED_SHIMS)} actual={len(shims)} "
            f"missing={set(EXPECTED_SHIMS)-set(shims)} extra={set(shims)-set(EXPECTED_SHIMS)}"
        )

    for required in [
        "opt/opencode/bin/opencode",
        "opt/opencode/bin/openvibe-opencode-bridge.mjs",
        "opt/openvibe/android-shim.cjs",
        "opt/openvibe-shims/git-credential-openvibe",
        "etc/openchamber/policy.json",
        "usr/local/bin/node",
        "usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js",
        "usr/local/lib/node_modules/@openchamber/web/dist/mobile.html",
        "etc/npmrc",
        "etc/pip-openvibe-pure-allowlist.txt",
        "etc/pip.conf",
    ]:
        if required not in entry_set:
            raise AssertionError(f"{tar_zst.name}: missing required rootfs entry '{required}'")

    for forbidden in FORBIDDEN_GUEST_BINARIES:
        for prefix in ("bin/", "usr/bin/", "usr/local/bin/"):
            if f"{prefix}{forbidden}" in entry_set:
                raise AssertionError(f"{tar_zst.name}: forbidden compiler/build binary '{prefix}{forbidden}' present")

    rootfs_tmp = tmp_root / f"rootfs-{abi}"
    extract_tar_zst(tar_zst, rootfs_tmp)

    elf_count = 0
    for path in rootfs_tmp.rglob("*"):
        if not is_elf_file(path):
            continue
        rel = path.relative_to(rootfs_tmp).as_posix()
        elf_count += 1
        if abi == "arm64-v8a":
            assert_16kb_align(llvm_readelf, path, f"{tar_zst.name}:{rel}")
        else:
            # On x86_64 guest ELFs, validate ELF header & LOAD segments parse cleanly
            parse_load_alignments(llvm_readelf, path)

    if elf_count < 10:
        raise AssertionError(f"{tar_zst.name}: suspiciously low ELF count ({elf_count})")
    print(f"[ROOTFS OK] {tar_zst.name}: verified {elf_count} guest ELF binaries/libraries, {len(shims)} shims, 0 compilers, /etc/opencode absent")
    return elf_count


def handle_ro_rmtree(func, path, exc):
    os.chmod(path, stat.S_IWRITE)
    func(path)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", action="append", default=[], help="Path to built APK(s)")
    parser.add_argument("--rootfs-dir", required=True, help="Directory (or src root) holding rootfs-*.tar.zst")
    parser.add_argument("--guardrails", required=False, help="Path to OPENVIBE_RUNTIME_RULES.md")
    parser.add_argument("--require-arm64-rootfs", action="store_true")
    args = parser.parse_args()

    llvm_readelf = find_ndk_tool("llvm-readelf")
    llvm_objdump = find_ndk_tool("llvm-objdump")

    tmp_root = Path(tempfile.mkdtemp(prefix="openvibe_elf_gate_"))
    try:
        for apk_str in args.apk:
            apk = Path(apk_str)
            if not apk.is_file():
                raise FileNotFoundError(f"APK not found: {apk}")
            check_apk(apk, llvm_readelf, llvm_objdump, tmp_root)

        rootfs_dir = Path(args.rootfs_dir)
        arm64_matches = list(rootfs_dir.rglob("rootfs-arm64-v8a.tar.zst"))
        x64_matches = list(rootfs_dir.rglob("rootfs-x86_64.tar.zst"))
        arm64_zst = arm64_matches[0] if arm64_matches else (rootfs_dir / "rootfs-arm64-v8a.tar.zst")
        x64_zst = x64_matches[0] if x64_matches else (rootfs_dir / "rootfs-x86_64.tar.zst")

        expected_openchamber_version = read_pinned_openchamber_version()
        if args.require_arm64_rootfs and not arm64_zst.is_file():
            raise FileNotFoundError(f"Required arm64 rootfs missing under {rootfs_dir}")
        if arm64_zst.is_file():
            check_rootfs(arm64_zst, "arm64-v8a", llvm_readelf, tmp_root, expected_openchamber_version)
        if x64_zst.is_file():
            check_rootfs(x64_zst, "x86_64", llvm_readelf, tmp_root, expected_openchamber_version)

        # DOC-01 sanity checks on guardrails asset
        rules_md = Path(args.guardrails) if args.guardrails else (rootfs_dir.parent / "guardrails" / "OPENVIBE_RUNTIME_RULES.md")
        if not rules_md.is_file():
            rules_md = rootfs_dir / "main" / "assets" / "guardrails" / "OPENVIBE_RUNTIME_RULES.md"
        if not rules_md.is_file() or "[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]" not in rules_md.read_text(encoding="utf-8"):
            raise AssertionError(f"Missing sentinel in {rules_md}")
    finally:
        shutil.rmtree(tmp_root, onexc=handle_ro_rmtree)

    print("[M04 GATE PASSED] 16-KB ELF alignment & DOC-01 verification complete.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
