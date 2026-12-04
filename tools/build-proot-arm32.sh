#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PR_ROOT="$ROOT/third_party/oonid-pr"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$NDK" || ! -x "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi28-clang" ]]; then
  echo "Android NDK r27c is required (ANDROID_NDK_HOME)." >&2
  exit 1
fi

# The projector workflow rebuilds the updated PRoot source for ARM64 first.
# This step then creates the matching ARMv7 files before Gradle packages the
# armeabi-v7a APK split. Do not run it before build-proot-arm64.sh: this script
# applies the ARMv7 sysroot compatibility patch to scripts/build.sh.
# vendor/samba's .gitmodules entry uses SSH. Override the exact submodule
# URL in this checkout so a clean GitHub Actions runner never needs an SSH key.
git -C "$PR_ROOT" submodule sync -- vendor/samba
git -C "$PR_ROOT" config --local --replace-all submodule.vendor/samba.url \
  "https://github.com/samba-team/samba.git"
git -C "$PR_ROOT" submodule update --init vendor/samba

# Android's ARM EABI seccomp filter blocks rseq (398) and fchmodat2 (452).
# Teach PRoot the ARM32 syscall numbers and emulate fchmodat2(flags=0).
python3 "$ROOT/tools/patch-proot-arm32-syscalls.py" "$PR_ROOT"

# The pinned upstream build script uses the compiler triple for the sysroot directory too.
# NDK r27c names the ARMv7 sysroot library directory arm-linux-androideabi,
# while the compiler executable remains armv7a-linux-androideabi28-clang.
python3 - "$PR_ROOT/scripts/build.sh" <<'PY'
from pathlib import Path
import sys

build_script = Path(sys.argv[1])
source = build_script.read_text()
old = '    cp -a "${ndk_sysroot}/usr/lib/${triple}" "${sysroot}/usr/lib/"'
new = '    cp -a "${ndk_sysroot}/usr/lib/arm-linux-androideabi" "${sysroot}/usr/lib/"'
if old not in source:
    raise SystemExit("Could not apply the ARMv7 NDK sysroot compatibility patch")
build_script.write_text(source.replace(old, new, 1))
PY

# Bionic's ARM32 static-TLS layout requires the PT_TLS segment itself to
# begin on a 32-byte boundary (p_vaddr % p_align == 0). A C __thread variable
# with aligned(64) was not sufficient: Clang emitted the TLS section with the
# original 8-byte alignment, so the post-link verifier still saw p_vaddr%32=24.
#
# Emit a real, initialized SHF_TLS .tdata input section with sh_addralign=64.
# Put the sentinel first in this dedicated object file and force its symbol
# into the final link, so it cannot be discarded as an unreferenced section.
python3 - "$PR_ROOT/src/proot/src/tls-align.c" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
replacement = r'''__asm__(
    ".section .tdata,\"awT\",%progbits\n"
    ".balign 64\n"
    ".globl _tls_align_dummy\n"
    ".type _tls_align_dummy,%object\n"
    "_tls_align_dummy:\n"
    ".byte 1\n"
    ".zero 63\n"
    ".size _tls_align_dummy,64\n"
    ".previous\n"
);
'''
if source.strip() != replacement.strip():
    accepted = (
        "__attribute__((aligned(64))) __thread char _tls_align_dummy[64] __attribute__((used));",
        "__attribute__((aligned(64))) __thread char _tls_align_dummy[64] __attribute__((used)) = { 1 };",
    )
    if source.strip() not in accepted:
        raise SystemExit("Unexpected upstream tls-align.c; refusing an unsafe overwrite")
    path.write_text(replacement)
PY

# Use real ELF TLS for every PRoot translation unit, not Clang's emulated-TLS
# runtime. Upstream added this after the pinned revision; the .tdata sentinel
# below supplies the Bionic-aligned PT_TLS segment for 32-bit ARM.
python3 - "$PR_ROOT/scripts/build.sh" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
old = 'local cflags="--sysroot=${sysroot} -I${sysroot}/usr/include -ffile-prefix-map=${PROJECT_ROOT}/="'
new = 'local cflags="--sysroot=${sysroot} -I${sysroot}/usr/include -ffile-prefix-map=${PROJECT_ROOT}/= -fno-emulated-tls"'
if new not in source:
    if source.count(old) != 1:
        raise SystemExit("Could not enable real ELF TLS for the ARM32 PRoot build")
    path.write_text(source.replace(old, new, 1))
PY

# Force the TLS sentinel to remain in the static executable. This is also
# safe if LLD is later invoked with section garbage collection enabled.
python3 - "$PR_ROOT/scripts/build.sh" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
old = 'local ldflags="--sysroot=${sysroot} -L${sysroot}/usr/lib -ltalloc -static -Wl,-z,noexecstack,-z,max-page-size=16384"'
new = 'local ldflags="--sysroot=${sysroot} -L${sysroot}/usr/lib -ltalloc -static -Wl,-u,_tls_align_dummy,-z,noexecstack,-z,max-page-size=16384"'
if new not in source:
    if source.count(old) != 1:
        raise SystemExit("Could not add the required ARM32 TLS sentinel linker reference")
    path.write_text(source.replace(old, new, 1))
PY

"$PR_ROOT/scripts/build.sh" --arch=arm --ndk-path="$NDK"

# Upstream strips the final PRoot ELF, so its symbol table is intentionally
# absent and a post-link symbol-name grep is not a valid sentinel check.
# Instead, verify the final packaged executable's PT_TLS segment directly
# below; the strict ELF verifier checks its alignment, file offset and
# zero Bionic address skew without modifying the ELF header unsafely.
# Upstream skips its post-link TLS header fix for ELF32. The initialized,
# 64-byte-aligned .tdata sentinel above must make the linker emit a Bionic-
# compatible PT_TLS with p_align >=32 and p_vaddr % p_align == 0.
# aborts before PRoot starts unless the ARM32 PT_TLS segment has zero-skew
# 32-byte alignment. Patch and verify the exact native executable we package.
python3 "$ROOT/tools/fix-arm32-elf-tls.py" --self-test
python3 "$ROOT/tools/fix-arm32-elf-tls.py" "$PR_ROOT/build/out/arm/proot"

RUST_TARGET="armv7-linux-androideabi"
RUST_LINKER="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi28-clang"
rustup target add "$RUST_TARGET"

# pr-cli embeds the integration-test executable at compile time. Build the
# ARMv7 variant first and point the embedded include_bytes! at that artifact.
(
  cd "$PR_ROOT/src/proot-integration-test"
  CC="$RUST_LINKER" \
    CC_armv7_linux_androideabi="$RUST_LINKER" \
    AR="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar" \
    AR_armv7_linux_androideabi="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar" \
    CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$RUST_LINKER" \
    cargo build --release --target "$RUST_TARGET"
)

python3 - "$PR_ROOT/src/pr-cli/src/cmd_test.rs" "$RUST_TARGET" <<'PY'
from pathlib import Path
import sys

source_file = Path(sys.argv[1])
target = sys.argv[2]
source = source_file.read_text()
old = "proot-integration-test/target/aarch64-linux-android/release/proot-integration-test"
new = f"proot-integration-test/target/{target}/release/proot-integration-test"
if old not in source:
    raise SystemExit("Could not locate the embedded integration-test binary path")
source_file.write_text(source.replace(old, new, 1))
PY

(
  cd "$PR_ROOT/src/pr-cli"
  # Build only the runtime CLI. The upstream enosys_test helper is an
  # aarch64-only diagnostic binary and is not packaged into the Android app.
  CC="$RUST_LINKER" \
    CC_armv7_linux_androideabi="$RUST_LINKER" \
    AR="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar" \
    AR_armv7_linux_androideabi="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar" \
    CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$RUST_LINKER" \
    cargo build --release --target "$RUST_TARGET" --bin pr-cli
)

NATIVE_OUT="$PR_ROOT/android/proot-engine/src/main/jniLibs/armeabi-v7a"
mkdir -p "$NATIVE_OUT"
cp "$PR_ROOT/build/out/arm/proot" "$NATIVE_OUT/libproot.so"
test -s "$PR_ROOT/build/out/arm/loader"
cp "$PR_ROOT/build/out/arm/loader" "$NATIVE_OUT/libproot-loader.so"
cp "$PR_ROOT/src/pr-cli/target/$RUST_TARGET/release/pr-cli" "$NATIVE_OUT/libpr-cli.so"
chmod 755 "$NATIVE_OUT"/*.so

READELF="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
for binary in "$NATIVE_OUT/libpr-cli.so" "$NATIVE_OUT/libproot.so" "$NATIVE_OUT/libproot-loader.so"; do
  "$READELF" -h "$binary" | grep -Eq 'Class:[[:space:]]+ELF32'
  "$READELF" -h "$binary" | grep -Eq 'Machine:[[:space:]]+ARM'
done

echo "ARMv7 PRoot runtime built and verified in $NATIVE_OUT"
