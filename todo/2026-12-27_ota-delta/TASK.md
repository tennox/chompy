# Delta OTA for the chompy fork

**Status:** Research phase
**Goal:** The fork build on manu's Neo (debug-signed, host-baked) self-updates over the air with
**delta downloads** — the same shape as Robbi's OTA (`wovin/watch`), which manu explicitly asked
for ("I want ota-diff", 2026-12-27) over the cheap GitHub-releases alternative.

## Decided (2026-12-27)

- **Feed:** Robbi-style IPNS manifest (`latest.json`) over `ucan.zt.ax/ipns/<label>/…`, NOT GitHub
  releases. New IPNS label needed (e.g. `chompy-fork-update`).
- **Delta:** `dev.txlab:ota-diff-android` (same lib Robbi uses, currently 0.8.0 from the GitLab
  package registry, project 85285544).
- **versionCode:** `git rev-list --count HEAD` (currently 86 > upstream's 64), never hand-picked —
  Robbi's rule. Upstream's manual `versionCode = 64` in `app/build.gradle.kts` gets overridden.
- **Signing stays the laptop's debug keystore** (`~/.android/debug.keystore`) — that is what the
  Neo already trusts; a key switch would mean uninstall + data wipe. (Robbi's feed signs with the
  same keystore, so the pattern is proven for manu's devices.)
- **Publish is manual, agent-discretion** — after each upstream merge or local fix.
- **First OTA install after this lands still needs an adb sideload** (or rather: whatever build is
  current on the Neo must get the new updater baked in once, via adb; everything after is OTA).

## Key reference points

- Robbi client contract: `wovin/watch` `phone/src/main/java/app/note3/robbi_native/update/`
  (`Updater.kt`, `UpdateManifest.kt`, `DiffUpdater`/delta prefs, `UpdateDownloadWorker`).
- Robbi publish contract: `wovin/watch` `scripts/publish-update.nu` + `scripts/PUBLISHING.md` +
  `todo/2026-*_ota-*` taskdirs (hard-won rules).
- Chompy's existing updater (GitHub feed, complete client flow):
  `app/src/main/java/com/jeffarese/rexmobile/model/Updater.kt`, `ReleaseFeed.kt`,
  `UpdateJob.kt`; wired in `AppModel.kt:170` (feed null when `BuildConfig.UPDATE_REPO` blank —
  `app/build.gradle.kts:46` bakes it empty for debug builds).
- Chompy test surface: `app/src/test/.../model/UpdaterTest.kt`.

## Progress notes

- 2026-12-27: merge of upstream 0.5.15 done (`582df6a`), fork build sideloaded to Neo (vCode 64).
  Taskdir created; two Explore agents extracted Robbi's client + publish contracts (→ research/).
- 2026-12-27: **implemented** — IPNS key `chompy-ota` created
  (`<chompy-ota key name, resolved at runtime>`);
  `UpdateFeed` interface extracted, `ManifestFeed` (IPNS manifest + ota-diff) written,
  `Updater` compares by versionCode + reconcile/onInstalled hooks, `AppModel` picks the feed
  by baked BuildConfig, gradle: git-count versionCode, `versionName=0.5.15.<count>`,
  `UPDATE_URL` baked for debug only, `dev.txlab:ota-diff-android:0.8.0` + GitLab repo,
  `scripts/publish-ota.nu` written (guards: dirty refuse, feed-cert apksigner, aapt
  version==manifest, env gate; diff-upload + manifest IPNS republish + warm cache).
  Tests: `ManifestFeedTest` added; `UpdaterTest` must stay green (running).
- Next: green tests → dry-run publish → build+sideload the new-updater build to Neo (window
  needed!) → first real publish → second publish proves the delta round trip.
