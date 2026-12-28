# PLAN — delta OTA for the chompy fork

Modeled 1:1 on Robbi's channel (`wovin/watch`), per manu's "I want ota-diff" (2026-12-27).
Research: `research/client-contract.md`, `research/publish-contract.md` (extraction reports).

## Shape

**Feed:** IPNS manifest `latest.json` under the `chompy-ota` key's name (the key's k51 name is
NOT in the repo — the repo is public; builds read the full URL from untracked `local.properties`
`rex.updateUrl`, and `scripts/publish-ota.nu` resolves it at runtime from
`~/.config/ucan-upload/ipns/chompy-ota.key`).
fields `{versionCode, versionName, apkUrl, notes, fullSha256, fullSizeBytes}`; APKs are
immutable `/ipfs/<cid>` links; only `latest.json` moves. Diff endpoint
`https://ucan.zt.ax/diff/<baseCid>/<targetCid>` (ucan-store-proxy, same host).

**versionCode:** `git rev-list --count HEAD` (currently 86), baked by Gradle, no silent
fallback (fails without .git). Never hand-picked. Refuse publishes from a dirty tree
(chompy's versionName is upstream's plain "0.5.15" — no `-dirty` marker, so dirty is
indistinguishable; Robbi tolerates dirty, we don't).

**Signing:** stays `~/.android/debug.keystore` (what the Neo trusts; Robbi's feed signs
with the same key).

## Client changes (app/)

1. `ReleaseFeed.kt`: extract `interface UpdateFeed { latest(); download(...) }`;
   `ReleaseFeed` implements it unchanged. `Release` gains optional `versionCode: Int?`.
2. New `ManifestFeed.kt`: parses `latest.json` → `Release`; `download` routes through
   `dev.txlab:ota-diff-android` (`DiffUpdater.obtainApk` — delta then full, sha256-gated),
   injected as a lambda so unit tests fake it. Proxy base `https://ucan.zt.ax`.
3. `Updater.kt`: compare by `versionCode` when the release carries one (else the existing
   string compare — GitHub path unchanged); on UpToDate call `reconcileInstalledCid`
   (stale-base repair); record `onInstalled(apkUrl, versionKey)` before handing the APK to
   Android. Install flow stays Chompy's PackageInstaller session (better than Robbi's
   ACTION_VIEW) — nothing else changes: metered gating, quiet-install, UpdateJob all keep
   working.
4. `AppModel.kt`: feed = ManifestFeed when `BuildConfig.UPDATE_URL` non-blank, else
   ReleaseFeed when `UPDATE_REPO` non-blank, else null.
5. `app/build.gradle.kts`:
   - `versionCode` → git-count (property `chompyVersionCode` override for tests/tools);
   - new `UPDATE_URL` BuildConfigField: baked in `debug` from `local.properties rex.updateUrl`
     / `-Prex.updateUrl` (empty → updater off; **no source default** — public repo rule),
     `""` in release/play — upstream's GitHub path stays authoritative there;
   - `settings.gradle.kts`: GitLab maven repo (public, anonymous) for `dev.txlab`;
   - dependency `dev.txlab:ota-diff-android:0.8.0`.

## Publish side (scripts/)

`scripts/publish-ota.nu` (Nushell), modeled on `publish-update.nu`, keeping its load-bearing
guards: env gate (names only), apksigner cert must equal the feed keystore, aapt versionCode
must equal git-count (manifest == APK == HEAD), pack → CID, `ucan-upload upload --diff-base
<prev>` (hard error on failure, auto-fallback to full upload), manifest republish under
`--name chompy-ota` (the only IPNS-mutable upload), local archive `tmp/update-archive/`
(gitignored), `--warm-bases` pre-requests `/diff/` for older bases, `--dry-run` stages only.

## Rollout

1. Implement + unit tests (UpdaterTest must stay green; add ManifestFeed tests).
2. Build, sideload onto Neo in an agreed window (one last manual install).
3. Create IPNS key `chompy-ota`, first publish, second publish → verify the Neo takes it
   over the air (delta from the first).
