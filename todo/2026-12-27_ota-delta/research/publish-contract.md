# Robbi OTA publish pipeline — extraction report

Extracted 2026-12-27 by an Explore agent from `~/dev/wovin/watch`.

## 1. `scripts/publish-update.nu` (595 lines)

**Flags** (`def main`, lines 206–212):

```
--skip-build          # reuse already-built APK
--dry-run             # build + stage tmp/update-dist/, no upload/IPNS
--notes: string = ""  # manifest "notes"; defaults to HEAD commit subject
--version-code: int = 0  # force versionCode (else git rev-list --count HEAD, line 308)
--warm-bases: int = 4    # pre-request proxy /diff generation for this many OLDER bases (0 disables)
--check-env              # env gate only, exit (used by Taskfile preconditions)
```

**Ordered pipeline**

1. `--check-env` path (line 215–229): only the env gate, exit.
2. TESTER_BUILD refuse (line 238–243) — see guards.
3. Dev-sig refuse if `--skip-build` (line 248–259) — see guards.
4. Preflight: `which` ucan-upload/git/task/curl; `UCAN_UPLOAD_SERVICE_URL`/`KEY`/`UCAN`
   non-empty; `./.env` exists; full env gate (line 266–302).
5. versionCode: git count or `--version-code`; dirty tree → warning only (two dirty publishes
   collide, commit first); notes from `--notes` or `git log -1 --pretty=%s` (line 304–318).
6. `.env` parsed into `build_env` + upserts `UPDATE_URL`, `PHONE_VERSION_CODE`,
   `PHONE_VERSION_NAME` (line 322–334).
7. Build: `with-env $build_env { ./gradlew ":phone:assembleDebug"
   -PphoneVersionCode=$vcode -PphoneVersionName=$vname "-PpublishBuild=true" }` — debug
   variant, but `publishBuild` → signed with the OTA cert.
8. Post-build: APK exists check; **apksigner cert check against `~/.android/debug.keystore`**
   (line 368–390).
9. Stage `tmp/update-dist/bin/phone-debug.apk`; `full_sha256` computed.
10. Archive: `tmp/update-archive/update-<vcode>.apk` (gitignored, never pruned; high vcodes
    skipped).
11. **aapt versionCode check on staged APK** → refuse on mismatch (line 443) — guards a
    concurrent build clobbering the shared output.
12. `ucan-upload pack -c -q <apk> -o tmp/update-dist/apk.car` → `apk_cid`;
    `apk_url = https://ucan.zt.ax/ipfs/<cid>`.
13. Manifest `latest.json`: `{versionCode, versionName, apkUrl, notes, fullSha256,
    fullSizeBytes}` (line 466–483) → `tmp/update-dist/`.
14. `--dry-run` returns now.
15. Upload: if archived prev + CLI supports `--diff-base`:
    `ucan-upload upload --diff-base $prev.file <apk>` (fail = hard error; auto-fallback =
    warn). Else full upload.
16. Manifest republish: `mkdir tmp/update-dist/manifest; cp latest.json;
    ucan-upload upload <manifest_dir> --name robbi-phone-update` — the ONLY IPNS-mutable
    upload.
17. `warm_diff_cache prev_candidates apk_cid warm_bases` — sequential
    `curl https://ucan.zt.ax/diff/<baseCid>/<targetCid> -m 900` via `nohup sh -c '…' &`
    (cold gens take ~130 s; warms N–1 extra bases beyond the write-through one).

**Guards (all hard exits):**

- `TESTER_BUILD` set in env → "A tester APK carries no ingest target and no updater by
  design." (line 240)
- `--skip-build` + APK signed with `~/.android/debug.keystore.ota` → refused (line 254)
- Missing tool/upload-credential vars / `.env` / required baked vars → "that is how v672 went
  out", **names only** (line 282–302)
- apksigner unreadable → not published; sha ≠ feed cert → not published (line 376–388)
- Baked versionCode ≠ manifest → "would OTA-loop" (line 443)

## 2. IPNS mechanics

- Name `<robbi-phone-update key name>` / label
  `robbi-phone-update` (script line 67–68).
- Key file `~/.config/ucan-upload/ipns/robbi-phone-update.key` (script header line 13); the
  key is auto-created + registered under that label on first `upload --name` (run
  `ucan-upload ipns list` to inspect).
- `ucan-upload ipns` subcommands available: `generate | sign | push | resolve | list |
  key-info` — the publish path never calls them directly; `upload --name <label>` (or
  `--new-name`, `-N`, `--key-file`) does the repoint.
- Manifest URL `https://ucan.zt.ax/ipns/<name>/latest.json` (line 300–302), cached in
  `build_env.UPDATE_URL`, baked into BuildConfig.
- **Only `latest.json` lives under IPNS.** Binaries are per-file CID (`ucan-upload pack` of
  the bare FILE, not a wrapping dir) → immutable `https://ucan.zt.ax/ipfs/<cid>` links
  (header comment lines 27–36; the `--diff-base` upload always pins the bare file CID, never
  a shared-dir CID).

## 3. Taskfile wiring

- `phone:publish` (Taskfile.yml:337–348): precondition `nu scripts/publish-update.nu
  --check-env`; cmd `nu scripts/publish-update.nu {{.CLI_ARGS}}`.
- `phone:build:release` (:231–272): same env-gate prelude, then
  `./gradlew :phone:assembleRelease -PphoneVersionCode={{.VC}}
  -PphoneVersionName=dev-{{.SHA}} -PpublishBuild=true`.
- `phone:install` (:109–131) deliberately has NO env guard (debug is day-to-day); uses
  `pm install -r -d -t` (downgrades allowed).

**Signing (`phone/build.gradle.kts` + `scripts/dev-signing-key.nu`)**

- `-PpublishBuild=true` is the feed-eligibility marker; `defaultConfig` bakes
  `BuildConfig.PUBLISH_BUILD`; `debug.signingConfig = if (publishBuild) homeDebug else
  localDebug`; release always `homeDebug` (`~/.android/debug.keystore`, password `android`).
- `testerBuild && publishBuild` → `GradleException` (hard build error). Tester bakes
  `UPLOAD_URL`/`API_TOKEN`/`UPDATE_URL` EMPTY.
- Dev keystore `~/.android/debug.keystore.ota` created idempotently by
  `dev-signing-key.nu init` — a **different keypair** (so Android install-by-cert rules
  refuse a dev APK over the real one); `show` prints both SHA-256. `init` FAILS if the two
  certs turn out equal ("the whole guard is theatre").

## 4. Hard-won rules (from the 4 taskdirs)

1. **versionCode = `git rev-list --count HEAD` is per-branch** (2026-11-30): feed published
   656 while Neo ran 660 via `adb install` → updater correctly said UpToDate, silent for a
   week. Rec. (manu's call): monotonic stored counter + a client-side loud "feed behind by N"
   (still unimplemented — 2026-12-01). Interim: publish more from main.
2. **Never hand-pick a versionCode above the git count on a real device** (PUBLISHING.md,
   +memory 400100e: `--version-code=1000` blocked all installs until `adb uninstall` wiped
   data). Hand-picks only via `phone:build:release -- --version-code=N` + manual install.
3. **`-dirty` ≠ unpublishable** (2026-11-15): only scratch files make it dirty; a published
   `-dirty` build still diffs fine. The predicate `runningBuildIsUnpublishable()` guards the
   app-level consent path, NOT the library transfer; manifests/notes must not claim the full
   APK size when dirty.
4. **Split-publish semantics** (2026-11-05): publish FIRST, library refactor after when >45
   min (and every publish is its own commit — history is the lineage).
5. **`Result.failure()` on the one-shot worker is terminal** (2026-12-01 fix): retried via
   `UpdateRetryPolicy` (retry 1004/data-errors/connresets/5xx/checksum, MAX=4, backoff 30 s
   exp) — a transient hiccup never kills an update or the 6 h periodic schedule.
6. **Order is structural**: deltas promptless on any network; full downloads only
   unconsented where NONE; consent dialog only after delta failed; install prompt only after
   verified staged APK.

## 5. Feed layout & device side

- Uploaded binaries on ucan.zt.ax under `/ipfs/<cid>` (immutable, each an individual file
  CAR); manifest directory under the IPNS name `/ipns/<name>/latest.json`. Local archive:
  `tmp/update-archive/`. The diff endpoint (`GET /diff/<baseCid>/<targetCid>`) is on the
  **ucan-store-proxy** service; `/upload/diff` for the CLI's `--diff-base`, `/diff/` for the
  proxy.
- `otadiff.xml` shared_prefs (device, written by the ota-diff library): key = **base CID of
  the running build** used for `GET /diff/<base>/<target>`, plus a one-shot "this can't be a
  diff target" sentinel. Read via `DiffUpdater.java`.
