package com.jeffarese.rexmobile.model

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The fork's delta-OTA feed: parsing the IPNS manifest, forwarding its lifecycle hooks to the
 * diff machinery, and the Updater comparing versions by versionCode when the feed publishes one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ManifestFeedTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val apk = ByteArray(4_096) { it.toByte() }
    private var manifest = """{"versionCode":87,"versionName":"0.5.15.87","apkUrl":"https://ucan.zt.ax/ipfs/bafytarget","notes":"- New","fullSha256":"abc123","fullSizeBytes":4096}"""

    private val reconciled = CopyOnWriteArrayList<Int>()
    private val remembered = CopyOnWriteArrayList<Int>()
    private var downloaded: Release? = null

    private fun feed() = ManifestFeed(
        url = "https://ucan.zt.ax/ipns/chompy-ota/latest.json",
        fetch = { manifest },
        obtain = { release, dest, _ ->
            downloaded = release
            dest.writeBytes(apk)
        },
        reconcileBase = { reconciled.add(it.versionCode ?: -1) },
        rememberBase = { remembered.add(it.versionCode ?: -1) },
    )

    @Before fun setUp() {
        context.getSharedPreferences("updates", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun tearDown() = scope.cancel()

    // --- manifest parsing ------------------------------------------------------

    @Test fun parsesTheManifestIntoARelease() = runBlocking {
        val release = feed().latest()!!
        assertEquals(87, release.versionCode)
        assertEquals("0.5.15.87", release.version)
        assertEquals("https://ucan.zt.ax/ipfs/bafytarget", release.apkUrl)
        assertEquals("- New", release.notes)
        assertEquals("abc123", release.sha256)
        assertEquals(4096L, release.size)
    }

    @Test fun aMalformedManifestIsAFailedCheckNotACrash() = runBlocking {
        manifest = """{"apkUrl":"https://x"}"""
        try {
            feed().latest()
            fail("expected the malformed manifest to be rejected")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("malformed"))
        }
    }

    @Test fun downloadHandsThePublishedApkToTheUpdater() = runBlocking {
        val release = feed().latest()!!
        val dest = File.createTempFile("ota", ".apk")
        feed().download(release, dest) { _, _ -> }
        assertEquals(87, downloaded?.versionCode)
        assertTrue(dest.readBytes().contentEquals(apk))
    }

    // --- lifecycle hooks -------------------------------------------------------

    @Test fun installingForwardsTheBuildAsTheNextDeltasBase() {
        val f = feed()
        f.onInstalled(f.currentRelease())
        assertEquals(listOf(87), remembered)
    }

    @Test fun upToDateForwardsTheRunningBuildForBaseReconciliation() {
        val f = feed()
        f.onUpToDate(f.currentRelease())
        assertEquals(listOf(87), reconciled)
    }

    @Test fun feedsWithoutHooksDontThrow() {
        val bare = ManifestFeed(url = "u", fetch = { manifest }, obtain = { _, d, _ -> d.writeBytes(apk) })
        bare.onInstalled(bare.currentRelease())
        bare.onUpToDate(bare.currentRelease())
    }

    // --- the Updater over the manifest feed ------------------------------------

    private fun updater(currentCode: Int) = Updater(
        context, scope, feed(),
        currentVersion = "0.5.15.$currentCode", currentCode = currentCode,
        verify = { null }, metered = { false }, makeProfile = { null },
    )

    private fun ManifestFeed.currentRelease() = runBlocking { latest()!! }

    private fun <T> Updater.await(timeoutMs: Long = 5_000, test: (UpdateState) -> T?): T = runBlocking {
        withTimeout(timeoutMs) { state.first { test(it) != null } }.let { test(it)!! }
    }

    @Test fun aHigherVersionCodeIsNewerEvenWhenTheVersionStringTies() {
        // The numeric comparison is the point: a manifest whose versionName string would tie
        // (or compare wrongly) against the running build must still win on versionCode.
        manifest = """{"versionCode":87,"versionName":"0.5.15.86","apkUrl":"https://ucan.zt.ax/ipfs/bafytarget","fullSha256":"abc"}"""
        val u = updater(currentCode = 86)
        u.check(manual = true)
        val ready = u.await { (it as? UpdateState.Ready) }
        assertEquals(87, ready.release.versionCode)
    }

    @Test fun theFeedsOwnVersionClosesTheCheckAndRepairsTheBase() {
        manifest = """{"versionCode":86,"versionName":"0.5.15.86","apkUrl":"https://ucan.zt.ax/ipfs/bafyself","fullSha256":"abc"}"""
        val u = updater(currentCode = 86)
        u.check(manual = true)
        u.await { if (it is UpdateState.UpToDate) true else null }
        assertEquals(listOf(86), reconciled)
    }

    @Test fun anOlderVersionCodeChangesNothing() {
        manifest = """{"versionCode":85,"versionName":"0.5.15.85","apkUrl":"https://ucan.zt.ax/ipfs/bafyold","fullSha256":"abc"}"""
        val u = updater(currentCode = 86)
        u.check(manual = true)
        u.await { if (it is UpdateState.UpToDate) true else null }
        assertTrue(reconciled.isEmpty())
        assertNull(downloaded)
    }

    @Test fun handingTheApkToAndroidRecordsTheDeltaBase() {
        manifest = """{"versionCode":87,"versionName":"0.5.15.87","apkUrl":"https://ucan.zt.ax/ipfs/bafytarget","fullSha256":"abc"}"""
        val u = updater(currentCode = 86)
        u.check(manual = true)
        u.await { (it as? UpdateState.Ready) }
        u.install()
        // The library contract: recorded BEFORE the hand-off, while the installer still holds
        // the file — there is no "install succeeded" callback to record it afterwards.
        assertEquals(listOf(87), remembered)
    }
}
