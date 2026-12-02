# Projector build: Debian package-install crash on PRoot

## Reported failure

The projector failed while preparing Debian system libraries. The launch panel showed:

- `proot info: vpid 1: terminated with signal 11`
- package installation exit code `139` (SIGSEGV)
- no `lampa-dpkg-install.log` and no PRoot seccomp log

Exit code 139 means the PRoot process received SIGSEGV. It is not an ordinary APT dependency-resolution error.

## Source-level correction

The Android app pins its embedded PRoot engine as the `third_party/oonid-pr` git submodule. The old pin predates several upstream hard-link/rename fixes in PRoot's `link2symlink` extension. Debian's `dpkg` makes intensive use of hard links, renames and diversions while unpacking and configuring packages.

The projector branch updates that submodule to:

- `oonid/pr` commit `ff60a1204b4b3466e2bc8a2b8cd0a621aef598d1` (2026-11-22)
- Includes atomic allocation/re-pointing of hard-link groups, rollback after failed rename/link operations, validation of link counts, and additional hard-link integration tests.
- The upstream comparison from the previous pinned revision contains the `link2symlink.c` changes and the new `hardlink.rs` integration tests.

This is the likely native crash path indicated by the installation stage and the upstream code changes. The physical projector has not yet been used to verify the correction.

## Installation diagnostics

Before installing Debian packages, the app now runs two isolated PRoot preflights. First it round-trips a `dpkg-divert --add/--remove` rename. Then it creates a three-name hard-link group, checks `st_nlink`, renames one name and removes the others while checking that the count falls from 3 to 1. These operations exercise the same hard-link allocation, rename and unlink paths used by `dpkg` before the larger APT transaction begins.

The installer also creates the host-mounted `/tmp/lampa-dpkg-install.log` and redirects the complete wrapper output from the start, before the systemd diversion setup and package configuration. If PRoot crashes during preflight or later setup, the Android host can still read the partial log and report the last `__LAMPAC_STAGE`.

Exit code 139 is now identified explicitly as SIGSEGV.

## Native ABI coverage

The projector CI build compiles and packages fresh PRoot, loader and pr-cli binaries for both:

- `arm64-v8a` (ARM64)
- `armeabi-v7a` (ARMv7)

The ARM64 build runs first; the ARMv7 build follows. Both are built from the updated PRoot submodule and verified with `llvm-readelf` before the APK is assembled.

## ARM32 TLS linker correction

The first ARM32 build reached the post-link verifier but failed with:

`PT_TLS p_vaddr=0x89db8, p_align=8, p_vaddr % 32 = 24`.

The previous C `__thread __attribute__((aligned(64)))` marker did not raise the emitted TLS input-section alignment; the resulting PT_TLS remained 8-byte aligned. The corrected build replaces it with an explicit initialized ELF TLS input section in `tls-align.c`:

- `.section .tdata,"awT",%progbits` creates a real `SHF_TLS` PROGBITS section.
- `.balign 64` sets the input section alignment.
- A 64-byte initialized sentinel ensures the section is not an empty/zero-fill TLS section.
- `-Wl,-u,_tls_align_dummy` forces the sentinel into the static PRoot executable.
- The build checks that the sentinel symbol survived linking, then the ELF verifier checks PT_TLS address skew and alignment before packaging.

This corrects the linker input that determines PT_TLS layout instead of editing only the program-header alignment after linking.

## Validation

The GitHub Actions workflow runs the Gradle lint, unit-test and debug/release build tasks. The projector APK is published only after these steps succeed and only when the persistent signing key is configured.

A successful CI build validates compilation and unit tests. It does not replace an installation test on the physical projector.
