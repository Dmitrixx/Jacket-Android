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
# Point PRoot at the APK-packaged loader in nativeLibraryDir instead of an extracted cache copy.
python3 "$ROOT/tools/patch-proot-android-loader.py" "$PR_ROOT"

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

# The loader is executed by the Android kernel as a fixed-address trampoline.
# NDK Clang defaults to PIE, which makes the kernel relocate this ET_DYN image
# (observed at 0x26400000) while PRoot branches to LOADER_ADDRESS (0x20000000).
# Link the ARM32 loader as ET_EXEC so its PT_LOAD segments really land at the
# fixed address expected by PRoot.
python3 - "$PR_ROOT/src/proot/src/GNUmakefile" <<'PY'
from pathlib import Path
import sys

makefile = Path(sys.argv[1])
source = makefile.read_text()
old = 'LOADER_LDFLAGS$1 += -static -nostdlib -Wl$(BUILD_ID_NONE),-Ttext=$(LOADER_ADDRESS$1),--rosegment,-z,noexecstack,-z,max-page-size=16384'
new = 'LOADER_LDFLAGS$1 += -no-pie -static -nostdlib -Wl$(BUILD_ID_NONE),-Ttext-segment=0x1fffc000,-Ttext=$(LOADER_ADDRESS$1),--rosegment,-z,noexecstack,-z,max-page-size=16384'
if new not in source:
    if source.count(old) != 1:
        raise SystemExit("Could not apply ARM32 fixed-address non-PIE loader patch")
    source = source.replace(old, new, 1)
    makefile.write_text(source)
PY

# Use the upstream native ELF TLS sentinel. Do not replace it with a hand-written
# .tdata section: the compiler must lay out the real __thread object using the
# same TLS model as PRoot's other translation units. The build below adds
# -fno-emulated-tls and the verifier checks the final Bionic PT_TLS segment.
python3 - "$PR_ROOT/src/proot/src/tls-align.c" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
expected = "__attribute__((aligned(64))) __thread char _tls_align_dummy[64] __attribute__((used));"
if path.read_text().strip() != expected:
    raise SystemExit("Unexpected upstream tls-align.c; refusing to build an unverified ARM32 TLS sentinel")
PY

# Compile PRoot with native ELF TLS, not Clang's emulated TLS runtime.
# Without this, the aligned __thread sentinel is emitted as an emutls helper,
# PT_TLS stays at 8-byte alignment, and Bionic ARM32 sees a non-zero TLS skew.
python3 - "$PR_ROOT/scripts/build.sh" <<'PY'
from pathlib import Path
import sys

path = Path(sys.argv[1])
source = path.read_text()
old = 'local cflags="--sysroot=${sysroot} -I${sysroot}/usr/include -ffile-prefix-map=${PROJECT_ROOT}/="'
new = 'local cflags="--sysroot=${sysroot} -I${sysroot}/usr/include -ffile-prefix-map=${PROJECT_ROOT}/= -fno-emulated-tls"'
if new not in source:
    if source.count(old) != 1:
        raise SystemExit("Could not enable native ELF TLS for the ARM32 PRoot build")
    source = source.replace(old, new, 1)
    path.write_text(source)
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

# A PIE loader is unsafe here: Android ASLR moves it away from LOADER_ADDRESS,
# but the PRoot trampoline still branches to that fixed address. Fail the CI
# build immediately rather than shipping an ARM32 runtime that SIGSEGVs at boot.
python3 - "$NATIVE_OUT/libproot-loader.so" <<'PY'
import struct
import sys
from pathlib import Path

path = Path(sys.argv[1])
data = path.read_bytes()
if data[:4] != b"\\x7fELF" or data[4] != 1 or data[5] != 1:
    raise SystemExit("ARM32 PRoot loader is not a little-endian ELF32 binary")

e_type, e_machine = struct.unpack_from("<HH", data, 16)
e_entry = struct.unpack_from("<I", data, 24)[0]
e_phoff = struct.unpack_from("<I", data, 28)[0]
e_phentsize, e_phnum = struct.unpack_from("<HH", data, 42)

if e_type != 2 or e_machine != 40 or e_entry != 0x20000000:
    raise SystemExit(
        f"Unexpected ARM32 loader ELF identity: type={e_type} machine={e_machine} entry=0x{e_entry:x}"
    )

loads = []
has_interp = False
for index in range(e_phnum):
    offset = e_phoff + index * e_phentsize
    p_type, p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_flags, p_align = struct.unpack_from(
        "<IIIIIIII", data, offset
    )
    if p_type == 1:  # PT_LOAD
        loads.append((p_vaddr, p_vaddr + p_memsz, p_flags, p_align, p_offset))
    elif p_type == 3:  # PT_INTERP
        has_interp = True

if has_interp:
    raise SystemExit("ARM32 PRoot loader must not contain PT_INTERP")
if not loads:
    raise SystemExit("ARM32 PRoot loader has no PT_LOAD segments")

# Keep ELF headers and executable text in one compact address window.
# A distant first LOAD at 0x10000 makes Android 9's ARM kernel relocate
# the text mapping independently; the entry PC then points at an unmapped
# fixed address. The first LOAD must be immediately below LOADER_ADDRESS.
if min(item[0] for item in loads) != 0x1FFFC000:
    raise SystemExit(f"Unexpected first PT_LOAD address: {min(x[0] for x in loads):#x}")
if max(item[1] for item in loads) > 0x20010000:
    raise SystemExit("ARM32 PRoot loader PT_LOAD range is unexpectedly large")
if not any(start <= e_entry < end and (flags & 1) for start, end, flags, _, _ in loads):
    raise SystemExit("ARM32 PRoot loader entry point is not covered by an executable PT_LOAD")
if any(align < 0x4000 or ((vaddr - file_offset) & (align - 1)) != 0
       for vaddr, _, _, align, file_offset in loads):
    raise SystemExit("ARM32 PRoot loader PT_LOAD alignment is invalid")

print("ARM32 PRoot loader verified: ET_EXEC, compact PT_LOAD layout, entry=0x20000000")
PY

echo "ARMv7 PRoot runtime built and verified in $NATIVE_OUT"
