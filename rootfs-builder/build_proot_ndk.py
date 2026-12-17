#!/usr/bin/env python3
"""
Cross-compiles termux/proot (v5.1.107.105 @ 3135229) + static libtalloc 2.4.3
for arm64-v8a and x86_64 with:
- NO Patch A (upstream clone3/faccessat2/openat2/SIGSYS)
- Patch B (-EROFS guard on OPENVIBE_RO_CONFIG_HOST_DIR)
- PROOT_WITH_LIBANDROID_SHMEM UNSET
- PROOT_UNBUNDLE_LOADER + 16-KB ELF alignment (-z,max-page-size=16384 -z,common-page-size=16384)
"""

from __future__ import annotations

import os
import shutil
import stat
import subprocess
import sys
from pathlib import Path


def handle_ro_rmtree(func, path, exc):
    os.chmod(path, stat.S_IWRITE)
    func(path)


def main() -> int:
    script_dir = Path(__file__).resolve().parent
    repo_root = script_dir.parent
    patch_dir = script_dir / "native" / "proot-patches"
    cache_dir = Path(os.environ.get("OPENVIBE_ROOTFS_CACHE", "D:/Android/rootfs-cache" if os.name == "nt" else "/tmp/openvibe-rootfs-cache"))
    talloc_src = cache_dir / "talloc-2.4.3"
    proot_src = cache_dir / "proot"
    if not talloc_src.is_dir() or not proot_src.is_dir():
        raise FileNotFoundError(f"Expected cached sources at {talloc_src} and {proot_src}")

    ndk_home = os.environ.get("ANDROID_NDK_HOME")
    if not ndk_home:
        sdk_home = Path(os.environ.get("ANDROID_HOME") or ("D:/Android/Sdk" if os.name == "nt" else ""))
        ndk_dirs = sorted(sdk_home.glob("ndk/*"), reverse=True)
        if not ndk_dirs:
            raise FileNotFoundError("ANDROID_NDK_HOME not set and no NDK found under ANDROID_HOME")
        ndk_home = str(ndk_dirs[0])

    ndk = Path(ndk_home)
    host_tag = "windows-x86_64" if os.name == "nt" else "linux-x86_64"
    exe = ".exe" if os.name == "nt" else ""
    llvm_bin = ndk / "toolchains" / "llvm" / "prebuilt" / host_tag / "bin"
    make_exe = ndk / "prebuilt" / host_tag / "bin" / f"make{exe}"
    if not make_exe.is_file():
        make_exe = Path(shutil.which("make") or "make")

    clang_exe = str(llvm_bin / f"clang{exe}").replace("\\", "/")
    ar_exe = str(llvm_bin / f"llvm-ar{exe}").replace("\\", "/")
    strip_exe = str(llvm_bin / f"llvm-strip{exe}").replace("\\", "/")
    readelf_exe = str(llvm_bin / f"llvm-readelf{exe}").replace("\\", "/")
    objcopy_exe = str(llvm_bin / f"llvm-objcopy{exe}").replace("\\", "/")
    objdump_exe = str(llvm_bin / f"llvm-objdump{exe}").replace("\\", "/")

    work = cache_dir / "build-proot-work"
    if work.exists():
        shutil.rmtree(work, onexc=handle_ro_rmtree)
    work.mkdir(parents=True)
    shutil.copytree(proot_src, work / "src-proot", ignore=shutil.ignore_patterns(".git"))

    patch_exe = r"C:\Program Files\Git\usr\bin\patch.exe" if os.name == "nt" else (shutil.which("patch") or "patch")
    for patch_file in sorted(patch_dir.glob("*.patch")):
        subprocess.run([patch_exe, "-d", str(work / "src-proot"), "-p1", "-i", str(patch_file)], check=True)

    env = os.environ.copy()
    env.pop("PROOT_WITH_LIBANDROID_SHMEM", None)
    if os.name == "nt":
        env["PATH"] = r"C:\Program Files\Git\usr\bin;" + str(llvm_bin) + ";" + env.get("PATH", "")

    jni_libs = repo_root / "android" / "app" / "src" / "main" / "jniLibs"
    for abi, target, arch_flags in [
        ("arm64-v8a", "aarch64-linux-android33", "-march=armv8-a"),
        ("x86_64", "x86_64-linux-android33", ""),
    ]:
        out = work / abi
        out.mkdir(parents=True)
        inc = out / "talloc-inc"
        inc.mkdir()
        (inc / "replace.h").write_text(
            "#pragma once\n"
            "#include <stdio.h>\n#include <stdlib.h>\n#include <string.h>\n"
            "#include <stdarg.h>\n#include <stdint.h>\n#include <stdbool.h>\n"
            "#include <errno.h>\n#include <limits.h>\n#include <ctype.h>\n"
            "#include <unistd.h>\n#include <sys/types.h>\n"
            "#define _PUBLIC_\n"
            "#define HAVE_CONSTRUCTOR_ATTRIBUTE 1\n"
            "#define HAVE_VA_COPY 1\n"
            "#define HAVE_STRNLEN 1\n"
            "#ifndef MIN\n#define MIN(a,b) ((a)<(b)?(a):(b))\n#endif\n"
            "#ifndef MAX\n#define MAX(a,b) ((a)>(b)?(a):(b))\n#endif\n"
        )
        shutil.copy2(talloc_src / "talloc.h", inc / "talloc.h")

        subprocess.run([
            clang_exe, f"--target={target}", *([arch_flags] if arch_flags else []),
            "-O2", "-fPIC", "-I", str(inc),
            "-DHAVE_CONSTRUCTOR_ATTRIBUTE=1", "-DHAVE_VA_COPY=1", "-DHAVE_STRNLEN=1",
            "-DTALLOC_BUILD_VERSION_MAJOR=2", "-DTALLOC_BUILD_VERSION_MINOR=4", "-DTALLOC_BUILD_VERSION_RELEASE=3",
            "-c", str(talloc_src / "talloc.c"), "-o", str(out / "talloc.o"),
        ], env=env, check=True)
        subprocess.run([ar_exe, "rcs", str(out / "libtalloc.a"), str(out / "talloc.o")], env=env, check=True)

        abi_src = out / "proot-src"
        shutil.copytree(work / "src-proot", abi_src)
        src_dir = abi_src / "src"
        (src_dir / "build.h").write_text(
            "#ifndef BUILD_H\n#define BUILD_H\n#undef VERSION\n"
            "#define VERSION \"v5.1.107.105\"\n#define HAVE_PROCESS_VM\n#define HAVE_SECCOMP_FILTER\n#endif\n"
        )

        cc_cmd = f"{clang_exe} --target={target} {arch_flags}".strip()
        make_cmd = [
            str(make_exe),
            "-f", "GNUmakefile",
            f"CC={cc_cmd}",
            f"LD={cc_cmd}",
            f"STRIP={strip_exe}",
            f"OBJCOPY={objcopy_exe}",
            f"OBJDUMP={objdump_exe}",
            f"READELF={readelf_exe}",
            "GIT=true",
            "SRC=./",
            "PROOT_DISABLE_LOADER_32BIT=1",
            "PROOT_UNBUNDLE_LOADER=/data/local/tmp/openvibe-loader-placeholder",
            f"CPPFLAGS=-D_FILE_OFFSET_BITS=64 -D_GNU_SOURCE -I. -I{inc.as_posix()} -Wno-unused-parameter -Wno-sign-compare -Wno-implicit-function-declaration -Wno-deprecated-declarations",
            "CFLAGS=-Wall -Wextra -O2 -fPIE -Wno-implicit-function-declaration",
            f"LDFLAGS=-pie -L{out.as_posix()} -ltalloc -Wl,-z,noexecstack,-z,max-page-size=16384,-z,common-page-size=16384",
            "-j4",
            "proot",
        ]
        subprocess.run(make_cmd, cwd=src_dir, env=env, check=True)
        subprocess.run([strip_exe, str(src_dir / "proot")], env=env, check=True)

        dest = jni_libs / abi
        dest.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src_dir / "proot", dest / "libproot.so")
        shutil.copy2(src_dir / "loader" / "loader", dest / "libproot_loader.so")
        print(f"[proot] Installed {dest / 'libproot.so'} and libproot_loader.so")

    return 0


if __name__ == "__main__":
    sys.exit(main())
