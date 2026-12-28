# Robbi delta-OTA client contract (wovin/watch) — porting notes for chompy

Extracted 2026-12-27 by an Explore agent from `~/dev/wovin/watch`.

## 1. Build-time baking — `phone/build.gradle.kts`

**Manifest URL**: `UPDATE_URL` is a `defaultConfig` BuildConfig field, so it applies to **all**
build types/variants (debug + release):

```kotlin
// phone/build.gradle.kts:142
val updateUrl = if (testerBuild) "" else (System.getenv("UPDATE_URL")
    ?: "https://ucan.zt.ax/ipns/<robbi-phone-update key name>/latest.json")
// :259
buildConfigField("String", "UPDATE_URL", "\"$updateUrl\"")
```

- **Empty** iff `-PtesterBuild=true` (line 142); **non-empty always** for real builds (source
  fallback = live IPNS `latest.json`). Overridable per-build via env for a private feed.
- No per-buildType splitting; the `-PpublishBuild` flag (`:25`) only selects signing
  (`homeDebug` vs `localDebug` keystore, `:246-275`) — never the URL.
- `versionCode` is **mandatory**: `-PphoneVersionCode`/`PHONE_VERSION_CODE`, throws without it
  (`:69-77`). Comparison is integer vs `BuildConfig.VERSION_CODE`.

**Diff/patch endpoint — hardcoded, not configurable**: no BuildConfig/env. Private const in
`Updater.Companion`:

```kotlin
// Updater.kt:624-626
private const val PROXY_BASE_URL = "https://ucan.zt.ax"
// Updater.kt:412
val diffUrl = "$PROXY_BASE_URL/diff/$baseCid/$targetCid"
```

Same host serves manifest + APKs (`apkUrl` is a same-host `/ipfs/<cid>` immutable link; only
`latest.json` moves under the mutable IPNS name).

## 2. `ota-diff` dependency + API surface

`settings.gradle.kts:19-28` — public GitLab project, **anonymous read**, no credentials,
content-scoped:

```kotlin
maven {
    name = "GitLabOtaDiff"
    url = uri("https://gitlab.com/api/v4/projects/85285544/packages/maven")
    content { includeGroup("dev.txlab") }
}
```

`phone/build.gradle.kts:444`: `implementation("dev.txlab:ota-diff-android:0.8.0")` (pulls
`zstd-jni` transitively; comment :437-441 explains the CID-to-CID `/diff` superset of the old
`patchUrl`).

**API surface the app calls** (all from `Updater.kt`, imports :7-16):

| Call | Shape (as called) | Site |
|---|---|---|
| `DiffUpdater(...)` | `(context, proxyBaseUrl: String, fullDownloader: DownloadManagerDownloader)` | :102-120 |
| `tryDiff(...)` | `(apkUrl, fullSha256, versionKey, onProgress: (Float)->Unit, onStatus: (DownloadStatus)->Unit): File?` — cheap path only, null ⇒ no delta | :201-213 |
| `obtainApk(...)` | `(apkUrl, fullSha256, versionKey, onProgress, onStatus, allowOverRoaming: Boolean = false): File` — delta→full fallback internally, sha256-gated, verified-cache reuse | :469-483 |
| `reconcileInstalledCid(...)` | `(published: PublishedBuild(cid, sha256), installedApkSha256: () -> String?): BaseCidReconciliation` (`.Repaired` is the "was stale, fixed" outcome) | :520-523 |
| helpers | `parseCid(String): String?`, `installedApkSha256(context): String?`, `onInstalled(apkUrl, versionKey)`, `hasInstalledCid`, `clearAllCache()` | used :529-547, 492-495 |
| `DownloadManagerDownloader` | `(context, notificationTitle: (v)->String, allowOverMetered: Boolean, allowOverRoaming: Boolean)` | :108-118 |
| types | `DownloadStatus{progress: Float, phase: DownloadPhase, bytesSoFar/totalBytes/bytesPerSecond/etaSeconds: Long?}` ; `DownloadPhase.WAITING` ; sealed `UpdateStatus<M>`{`Idle`, `Checking`, `Downloading<M>(progress, waiting)`, `ConsentRequired<M>(roaming)`, `DownloadedWaiting<M>`, `InstallPrompt<M>`, `Failed(message, canRetry)`} ; `UpdatePolicy.preDownloadConsent(roaming, metered, downloadOnRoaming): PreDownloadConsent{NONE, METERED, ROAMING}` | read :278, :413 |

## 3. `Updater.kt` pipeline (`phone/.../update/Updater.kt`)

1. **Check** — `checkForUpdate()` (:149): blank `UPDATE_URL` ⇒ `Disabled` (:155); plain OkHttp
   `GET` of `manifestUrl` (:155). `manifestUrl` (:140-145): if `UPDATE_URL` ends with `.json` or
   has `?` use as-is, else append `/latest.json`. Timeouts (:146-149): connect 15 s / read 30 s /
   `callTimeout` 45 s (whole-request bound — `DownloadManagerDownloader` does *not* inherit these).
2. **Parse** — `UpdateManifest.parse` (`UpdateManifest.kt:36-49`): required `apkUrl`,
   `versionCode` (int); optional `versionName`, `notes`, `fullSha256`, `fullSizeBytes`. Old
   `patchUrl`/`fromVersionCode` gone since 2026-08-25.
3. **Compare** — `manifest.versionCode > BuildConfig.VERSION_CODE` ⇒ `Available` (:164); else
   `UpToDate` **plus** `reconcileDiffBase(manifest)` — the up-to-date branch is also where the
   base CID is reconciled (:170, :502-548).
4. **Decide** — `startDiffOrExplain` (:284-322): sticky delta-miss skip
   (`update_delta`/`delta_miss` prefs, :326-356), `runningBuildIsUnpublishable()` (:246,
   sideload guard = `!isPublishedVersionName(VERSION_NAME)` regex `^[0-9a-f]{7,40}(-dirty)?$`,
   :651) ⇒ `tryDiff` (:301); else `diagnoseDiffUnavailable` re-derives why (target has no CID,
   missing `fullSha256`, no base CID, base==target) and probes
   `GET $PROXY_BASE_URL/diff/$base/$target` to quote the server's real error (:355-462).
5. **Pref registry** — library prefs `otadiff` / key `installedApkCid` (:259-261); app prefs
   `update_settings` {`show_changelog_overview`, `show_download_indicator`,
   `download_on_roaming`} (`UpdatePrefs.kt:107-110`).
6. **Full fallback** — `obtainApk` (:475); full-APK URL = `manifest.apkUrl` itself (the same
   ±89 MB CID fetch), verified against `fullSha256`.
7. **Install** — `ACTION_VIEW` + FileProvider, `application/vnd.android.package-archive`,
   `FLAG_GRANT_READ_URI_PERMISSION` (:577-587). **Not** PackageInstaller sessions anymore —
   deliberately trades status callbacks for the native prompt (:567-576).
   `onInstalled(apkUrl, versionCode)` recorded **before** launching the installer (:492-495,
   :384-386) since there's no completion callback.

## 4. Background work — `UpdateDownloadWorker.kt` (same dir)

- Enqueued by `UpdateViewModel` after any "available" result (`requestDownload` = delta-first
  AUTO / `requestFullDownload` = FULL, :357-365) via unique work name `update_transfer`
  (:277), tag `update_transfer` (a.k.a `update_v<code>`), one-shot `OneTimeWorkRequest`,
  `Constraints: NetworkType.CONNECTED` only (:349) — no metered/roaming constraints at
  WorkManager level (those are policy decisions inside the transfer).
- Backoff: EXPONENTIAL from 30 s, ≤4 retries (`UpdateRetryPolicy`, MAX_RETRIES=4 /
  BACKOFF_SECONDS=30L).
- **Periodic** — `schedulePeriodic` (:425-450): 6-hour `PeriodicWorkRequest`, name
  `update_check_periodic`, `ExistingPeriodicWorkPolicy.KEEP`. Scheduled once from
  `Note3PhoneApplication.kt:253`. Deltas run promptless on any network; FULL only if
  `UpdatePolicy.mayDownloadWithoutPrompt` (:200-208) else worker reports `needsConsent`
  output key and stops (no install, no notification — staging is its end; install = next app
  open).
- Progress → WorkManager progress keys: `progress` (-1f=indeterminate), `waiting`,
  `retryReason`, `bytesSoFar/totalBytes/bytesPerSecond/etaSeconds` (:292-362).

## 5. UI state shape

- UI observes the library's own sealed `UpdateStatus<UpdateManifest>` StateFlow:
  `UpdateViewModel.status` (`UpdateViewModel.kt:69`).
- The `:ui` module never sees the framework: phone maps via
  `UpdateStatus<UpdateManifest>.toUiState()` (`update/UpdateUiStateMapping.kt:23`) into plain
  `UpdateUiState` (`ui/.../update/UpdateUiState.kt`): `phase: UpdatePhase{Idle, Checking,
  Downloading, ConsentRequired, DownloadedWaiting, InstallPrompt, Failed}`, `versionCode: Int?`,
  `progress=-1f`, `waiting`, `roaming`, `failureMessage`, `canRetry`, `retryReason`,
  `transfer: UpdateTransfer?{bytesSoFar,totalBytes,bytesPerSecond,etaSeconds}` all nullable).
- Consumers: `topBarUpdateHint(state, showDownloadIndicator): String?` → `"waiting"` / `"42%"`
  / `"update"` (`UpdateTopBarHint.kt:53`); `updateStatusLines(state): List<String>` → the
  sync-sheet's Update section incl. `fullSizeBytes`-based "89 MB" honesty line
  (`UpdateStatusLines.kt:25`); dialogs in `ui/UpdateDialog.kt` (Consent/InstallPrompt/Failed).
  `UpdateSettings` singleton StateFlow (`UpdatePrefs.settings`, :67).

## Gotchas for the port

- Sideload guard (`isPublishedVersionName`) is load-bearing for decision wording only, not
  security — the real gate is `fullSha256`.
- Differential state lives in **two** prefs files (`otadiff` / `update_delta`, plus
  `update_settings`).
- The whole protocol assumes the proxy computes `GET /diff/<base>/<target>` server-side zstd
  patches and serves `/ipfs/<cid>` binaries; `latest.json` must be republished per release
  (small) while the APK is immutable (once).
