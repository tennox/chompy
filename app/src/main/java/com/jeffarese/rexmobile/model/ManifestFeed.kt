package com.jeffarese.rexmobile.model

import android.content.Context
import com.jeffarese.rexmobile.BuildConfig
import dev.txlab.otadiff.DiffUpdater
import dev.txlab.otadiff.DownloadStatus
import dev.txlab.otadiff.PublishedBuild
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The fork's own update feed: the `latest.json` manifest scripts/publish-ota.nu publishes under an
 * IPNS name on ucan.zt.ax, with the APK fetched through dev.txlab:ota-diff-android.
 *
 * The manifest carries an integer versionCode, so versions compare by number — fork builds are
 * `"<upstream>.<git-count>"`, where string comparison across upstream merges would be fragile. The
 * delta path is the point of this feed: the library asks the proxy for a zstd patch between the
 * installed build's APK and the published one (`/diff/<baseCid>/<targetCid>` — a few hundred KB)
 * and falls back to the full APK only when no patch can produce it; either way the result passes
 * the manifest's sha256 gate before anything installs.
 *
 * [fetch], [obtain], [reconcileBase] and [rememberBase] are injected so tests exercise the feed's
 * decisions without a network or the diff machinery; [production] wires the real ones.
 */
class ManifestFeed(
    private val url: String,
    private val fetch: suspend (String) -> String,
    /** The published APK as a verified file at [dest], reporting bytes so far and total. */
    private val obtain: suspend (Release, File, (Long, Long) -> Unit) -> Unit,
    /** Diff-base reconciliation: make the recorded base describe the running APK again. */
    private val reconcileBase: ((Release) -> Unit)? = null,
    /** The delta base to remember when [release]'s APK has just been handed to the installer. */
    private val rememberBase: ((Release) -> Unit)? = null,
) : UpdateFeed {

    override suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        val o = Json.parseToJsonElement(fetch(url)).jsonObject
        val apkUrl = o.str("apkUrl")
        val versionCode = o.str("versionCode")?.toIntOrNull()
        if (apkUrl.isNullOrBlank() || versionCode == null) throw IOException("The update feed is malformed")
        Release(
            // The versionCode is the fork's version: "<upstream>.<git-count>", which is also what
            // the manifest publishes as versionName.
            version = o.str("versionName") ?: versionCode.toString(),
            versionCode = versionCode,
            notes = o.str("notes").orEmpty(),
            apkUrl = apkUrl,
            apkName = apkUrl.substringAfterLast('/'),
            size = o["fullSizeBytes"]?.jsonPrimitive?.longOrNull ?: 0,
            sha256 = o.str("fullSha256"),
        )
    }

    override suspend fun download(release: Release, dest: File, onProgress: (Long, Long) -> Unit) =
        withContext(Dispatchers.IO) { obtain(release, dest, onProgress) }

    override fun onInstalled(release: Release) {
        // Before the install hand-off, as the library requires: the installer still reads this file,
        // and there is no reliable "install succeeded" callback to record the base CID afterwards.
        runCatching { rememberBase?.invoke(release) }
    }

    override fun onUpToDate(release: Release) {
        // The manifest describes the build we're running: its CID is our own APK's, so a base that
        // drifted (an adb sideload, a restored backup) can be repaired — without this, every later
        // patch misses silently and each update pays a full download.
        runCatching { reconcileBase?.invoke(release) }
    }

    companion object {
        /**
         * The production feed: [url] is the manifest; [proxyBase] serves both the deltas
         * (`/diff/<base>/<target>`) and the immutable APKs (`/ipfs/<cid>`, what apkUrl points at).
         */
        fun production(context: Context, url: String, proxyBase: String): ManifestFeed {
            val http = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(45, TimeUnit.SECONDS) // bounds the WHOLE request: a slow-trickling
                .build()                           // gateway otherwise satisfies read timeouts forever
            val diff = DiffUpdater(context, proxyBase) // its own client: the patch fetch must not
                                                       // inherit the 45 s callTimeout above
            // The digest of an installed APK cannot change for the life of that install, and the
            // library only asks when it cannot settle the base itself: memoize per install, keyed on
            // versionCode + lastUpdateTime so a replaced APK is re-hashed on the next check.
            var memo: Pair<String, String?>? = null
            fun installedSha(): String? {
                val identity = runCatching {
                    val info = context.packageManager.getPackageInfo(context.packageName, 0)
                    "${BuildConfig.VERSION_CODE}:${info.lastUpdateTime}"
                }.getOrNull() ?: return DiffUpdater.installedApkSha256(context)
                memo?.let { (key, value) -> if (key == identity) return value }
                val digest = DiffUpdater.installedApkSha256(context)
                memo = identity to digest
                return digest
            }
            return ManifestFeed(
                url = url,
                fetch = { target ->
                    http.newCall(Request.Builder().url(target).build()).execute().use { r ->
                        if (!r.isSuccessful) throw IOException("The update feed answered ${r.code}")
                        r.body!!.string()
                    }
                },
                obtain = { release, dest, progress ->
                    val apk = diff.obtainApk(
                        apkUrl = release.apkUrl,
                        fullSha256 = release.sha256,
                        versionKey = release.versionKey,
                        onProgress = { fraction ->
                            val total = release.size.takeIf { it > 0 } ?: dest.length()
                            if (total > 0) progress((fraction * total).toLong(), total)
                        },
                        onStatus = { status: DownloadStatus ->
                            val bytes = status.bytesSoFar
                            val total = status.totalBytes
                            if (bytes != null && total != null && total > 0) progress(bytes, total)
                        },
                    )
                    if (!apk.copyTo(dest, overwrite = true).exists()) throw IOException("The download couldn't be saved")
                },
                reconcileBase = { release ->
                    DiffUpdater.parseCid(release.apkUrl)?.let { cid ->
                        diff.reconcileInstalledCid(
                            PublishedBuild(cid = cid, sha256 = release.sha256.orEmpty()),
                            installedApkSha256 = ::installedSha,
                        )
                    }
                },
                rememberBase = { release -> diff.onInstalled(release.apkUrl, release.versionKey) },
            )
        }

        /** A release's identity for the delta machinery: the manifest's versionCode when it has one. */
        private val Release.versionKey: String get() = versionCode?.toString() ?: version
    }
}
