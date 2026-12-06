# Lampac TorrServer source overlay

This directory contains the project-maintained TorrServer module source used by the Android build.

- Upstream repository: https://github.com/lampac-nextgen/lampac
- Upstream source path: `Modules/TorrServer/ModInit.cs`
- Pinned upstream commit: `7941d27e02d1ddcab242baaae92577fbd6140521`
- Upstream license: AGPL-3.0 (see `LICENSE-AGPL-3.0`)

The Android runtime installs this file to `/opt/lampac/module/TorrServer/ModInit.cs`
before starting Core.dll and reapplies it after Lampac synchronizes module sources.
It is therefore the actual source compiled by Lampac, not a best-effort text patch
against an unknown version downloaded at runtime.

Project changes:
- Select the TorrServer asset from .NET process architecture, not Android kernel uname.
- Preserve an existing user `settings.json`.
- Track the configured release/asset and retain a standard binary if the GStreamer
  asset is unavailable.
- Put expanded download success/failure statements in independent braced conditions.
- Guard the file-size check when the binary was not downloaded.
- Forward TorrServer stderr and exit status to the Lampac log.

The rest of the Lampac distribution and Core runtime still come from the official
release archive. This overlay owns the TorrServer source module; it is not a claim
that the entire Lampac Core is rebuilt from source in this repository.
