package dev.bilisail.bilisail

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

class LkStoreUpdateCheckerTest {

    private class InMemoryStoreState : LkStoreUpdateChecker.StoreState {
        override var lastCheckedAtMs: Long = 0L
        override var lastCheckedInstalledVersionCode: Long = 0L
        override var dismissedVersionCode: Long = 0L
        override var dismissedAtMs: Long = 0L
    }

    private fun updateResponseJson(
        code: Int = 0,
        found: Boolean = true,
        published: Boolean = true,
        hasUpdate: Boolean = true,
        latestVersion: String = "2.2.28",
        latestVersionCode: Long = 2228L,
        releaseNotes: String = "修复车机媒体联动稳定性",
    ): String {
        val data = JSONObject()
            .put("packageName", LkStoreUpdateChecker.LKSTORE_PACKAGE)
            .put("found", found)
            .put("published", published)
            .put("hasUpdate", hasUpdate)
            .put("latestVersion", latestVersion)
            .put("latestVersionCode", latestVersionCode)
            .put("releaseNotes", releaseNotes)
        return JSONObject()
            .put("code", code)
            .put("data", data)
            .toString()
    }

    @Test
    fun skipsSilentlyOnPhonesWithoutLkStoreInstalled() {
        val store = InMemoryStoreState()
        var deviceKeyQueried = false
        var httpCalls = 0
        val gate = AtomicBoolean(false)

        val checker = LkStoreUpdateChecker(
            packageLookup = { null },
            deviceKeyLookup = {
                deviceKeyQueried = true
                "should-not-be-called"
            },
            store = store,
            httpClient = object : LkStoreUpdateChecker.HttpClient {
                override fun get(url: String, timeoutMs: Int): LkStoreUpdateChecker.HttpResponse {
                    httpCalls++
                    error("Must never hit network when LKStore is not installed")
                }
            },
            clock = { 10_000L },
            coldStartGate = gate,
            logger = {},
        )

        assertNull(checker.checkForUpdate())
        assertFalse(deviceKeyQueried)
        assertEquals(0, httpCalls)
        assertEquals(0L, store.lastCheckedAtMs)
        assertFalse(gate.get())
    }

    @Test
    fun promptsWhenInstalledLkStoreIsOlderThanPublishedOnlineVersion() {
        val store = InMemoryStoreState()
        val requestedUrls = mutableListOf<Pair<String, Int>>()

        val checker = LkStoreUpdateChecker(
            packageLookup = { LkStoreUpdateChecker.InstalledPackage(versionCode = 210L, versionName = "1.0.110") },
            deviceKeyLookup = { "real-car-device-key-01" },
            store = store,
            httpClient = object : LkStoreUpdateChecker.HttpClient {
                override fun get(url: String, timeoutMs: Int): LkStoreUpdateChecker.HttpResponse {
                    requestedUrls.add(url to timeoutMs)
                    return LkStoreUpdateChecker.HttpResponse(
                        statusCode = 200,
                        body = updateResponseJson(
                            latestVersion = "2.2.28",
                            latestVersionCode = 2228L,
                            releaseNotes = "1. 统一总线升级\n2. 性能优化",
                        ),
                    )
                }
            },
            clock = { 1_000_000L },
            coldStartGate = AtomicBoolean(false),
            logger = {},
        )

        val prompt = checker.checkForUpdate()
        assertNotNull(prompt)
        assertEquals(210L, prompt!!.installedVersionCode)
        assertEquals("1.0.110", prompt.installedVersionName)
        assertEquals(2228L, prompt.latestVersionCode)
        assertEquals("2.2.28", prompt.latestVersionName)
        assertEquals("1. 统一总线升级\n2. 性能优化", prompt.releaseNotes)

        assertEquals(1, requestedUrls.size)
        val (url, timeoutMs) = requestedUrls[0]
        assertEquals(
            "https://shop.lynkco.store/api/update/check?packageName=site.lynkco.shop&versionCode=210&channel=production&deviceKey=real-car-device-key-01",
            url,
        )
        assertEquals(LkStoreUpdateChecker.HTTP_TIMEOUT_MS, timeoutMs)
        assertEquals(1_000_000L, store.lastCheckedAtMs)
        assertEquals(210L, store.lastCheckedInstalledVersionCode)

        // Second call within the same cold start must be skipped.
        assertNull(checker.checkForUpdate())
        assertEquals(1, requestedUrls.size)

        val message = LkStoreUpdateChecker.buildDialogMessage(prompt)
        assertTrue(message.contains("1.0.110 (vc210)"))
        assertTrue(message.contains("2.2.28 (vc2228)"))
        assertTrue(message.contains("1. 统一总线升级"))
    }

    @Test
    fun neverFalsePositivesWhenLocalVersionExceedsOnlineVersion() {
        val store = InMemoryStoreState()
        val requestedUrls = mutableListOf<String>()

        // Even if server erroneously sends hasUpdate=true with vc210 against local vc2227,
        // strict latestVersionCode > installedVersionCode guard must suppress the prompt.
        val checker = LkStoreUpdateChecker(
            packageLookup = { LkStoreUpdateChecker.InstalledPackage(versionCode = 2227L, versionName = "2.2.27") },
            deviceKeyLookup = { "lkstore-device" }, // placeholder must NOT be forwarded
            store = store,
            httpClient = object : LkStoreUpdateChecker.HttpClient {
                override fun get(url: String, timeoutMs: Int): LkStoreUpdateChecker.HttpResponse {
                    requestedUrls.add(url)
                    return LkStoreUpdateChecker.HttpResponse(
                        statusCode = 200,
                        body = updateResponseJson(
                            found = true,
                            published = true,
                            hasUpdate = true,
                            latestVersion = "1.0.110",
                            latestVersionCode = 210L,
                        ),
                    )
                }
            },
            clock = { 5_000_000L },
            coldStartGate = AtomicBoolean(false),
            logger = {},
        )

        assertNull(checker.checkForUpdate())
        assertEquals(1, requestedUrls.size)
        assertFalse("Placeholder deviceKey must not be passed", requestedUrls[0].contains("deviceKey="))
        assertEquals(5_000_000L, store.lastCheckedAtMs)
        assertEquals(2227L, store.lastCheckedInstalledVersionCode)
    }

    @Test
    fun fallsBackToSecondaryDomainOnlyOnIoExceptionNotOnHttpOrBusinessErrors() {
        // Case 1: Transport IOException -> retries fallback domain once and succeeds.
        val ioUrls = mutableListOf<String>()
        val ioStore = InMemoryStoreState()
        val ioChecker = LkStoreUpdateChecker(
            packageLookup = { LkStoreUpdateChecker.InstalledPackage(versionCode = 210L, versionName = "1.0.110") },
            deviceKeyLookup = { null },
            store = ioStore,
            httpClient = object : LkStoreUpdateChecker.HttpClient {
                override fun get(url: String, timeoutMs: Int): LkStoreUpdateChecker.HttpResponse {
                    ioUrls.add(url)
                    if (url.startsWith(LkStoreUpdateChecker.PRIMARY_BASE_URL)) {
                        throw SocketTimeoutException("connect timed out")
                    }
                    return LkStoreUpdateChecker.HttpResponse(
                        statusCode = 200,
                        body = updateResponseJson(latestVersion = "2.2.28", latestVersionCode = 2228L),
                    )
                }
            },
            clock = { 10_000L },
            coldStartGate = AtomicBoolean(false),
            logger = {},
        )
        val fallbackPrompt = ioChecker.checkForUpdate()
        assertNotNull(fallbackPrompt)
        assertEquals(2, ioUrls.size)
        assertTrue(ioUrls[0].startsWith("https://shop.lynkco.store/api/update/check?"))
        assertTrue(ioUrls[1].startsWith("https://lynkco.store/api/update/check?"))

        // Case 2: HTTP 500 -> must NOT fall back to secondary domain, and must NOT persist lastCheckedAtMs.
        val httpErrUrls = mutableListOf<String>()
        val httpErrStore = InMemoryStoreState()
        val httpErrChecker = LkStoreUpdateChecker(
            packageLookup = { LkStoreUpdateChecker.InstalledPackage(versionCode = 210L, versionName = "1.0.110") },
            deviceKeyLookup = { null },
            store = httpErrStore,
            httpClient = object : LkStoreUpdateChecker.HttpClient {
                override fun get(url: String, timeoutMs: Int): LkStoreUpdateChecker.HttpResponse {
                    httpErrUrls.add(url)
                    return LkStoreUpdateChecker.HttpResponse(statusCode = 503, body = "service unavailable")
                }
            },
            clock = { 20_000L },
            coldStartGate = AtomicBoolean(false),
            logger = {},
        )
        assertNull(httpErrChecker.checkForUpdate())
        assertEquals(1, httpErrUrls.size)
        assertEquals(0L, httpErrStore.lastCheckedAtMs)

        // Case 3: HTTP 200 with business code != 0 -> must NOT fall back.
        val bizErrUrls = mutableListOf<String>()
        val bizErrStore = InMemoryStoreState()
        val bizErrChecker = LkStoreUpdateChecker(
            packageLookup = { LkStoreUpdateChecker.InstalledPackage(versionCode = 210L, versionName = "1.0.110") },
            deviceKeyLookup = { null },
            store = bizErrStore,
            httpClient = object : LkStoreUpdateChecker.HttpClient {
                override fun get(url: String, timeoutMs: Int): LkStoreUpdateChecker.HttpResponse {
                    bizErrUrls.add(url)
                    return LkStoreUpdateChecker.HttpResponse(
                        statusCode = 200,
                        body = updateResponseJson(code = 40001),
                    )
                }
            },
            clock = { 30_000L },
            coldStartGate = AtomicBoolean(false),
            logger = {},
        )
        assertNull(bizErrChecker.checkForUpdate())
        assertEquals(1, bizErrUrls.size)
        assertEquals(0L, bizErrStore.lastCheckedAtMs)

        // Case 4: Both primary and fallback throw IOException -> silent null, no crash, no lastCheckedAtMs.
        val bothFailUrls = mutableListOf<String>()
        val bothFailStore = InMemoryStoreState()
        val bothFailChecker = LkStoreUpdateChecker(
            packageLookup = { LkStoreUpdateChecker.InstalledPackage(versionCode = 210L, versionName = "1.0.110") },
            deviceKeyLookup = { null },
            store = bothFailStore,
            httpClient = object : LkStoreUpdateChecker.HttpClient {
                override fun get(url: String, timeoutMs: Int): LkStoreUpdateChecker.HttpResponse {
                    bothFailUrls.add(url)
                    throw IOException("DNS failure")
                }
            },
            clock = { 40_000L },
            coldStartGate = AtomicBoolean(false),
            logger = {},
        )
        assertNull(bothFailChecker.checkForUpdate())
        assertEquals(2, bothFailUrls.size)
        assertEquals(0L, bothFailStore.lastCheckedAtMs)
    }

    @Test
    fun throttlesFor12HoursUnlessInstalledVersionChanges() {
        var nowMs = 1_000_000L
        var installedVc = 210L
        var httpCalls = 0
        val store = InMemoryStoreState()

        fun newColdStartChecker(): LkStoreUpdateChecker = LkStoreUpdateChecker(
            packageLookup = { LkStoreUpdateChecker.InstalledPackage(installedVc, "1.0.$installedVc") },
            deviceKeyLookup = { null },
            store = store,
            httpClient = object : LkStoreUpdateChecker.HttpClient {
                override fun get(url: String, timeoutMs: Int): LkStoreUpdateChecker.HttpResponse {
                    httpCalls++
                    return LkStoreUpdateChecker.HttpResponse(
                        statusCode = 200,
                        body = updateResponseJson(latestVersion = "2.2.28", latestVersionCode = 2228L),
                    )
                }
            },
            clock = { nowMs },
            coldStartGate = AtomicBoolean(false),
            logger = {},
        )

        // Initial cold start checks and prompts.
        assertNotNull(newColdStartChecker().checkForUpdate())
        assertEquals(1, httpCalls)

        // Next cold start within 12h for same installed version -> throttled (0 network calls).
        nowMs += LkStoreUpdateChecker.CHECK_INTERVAL_MS - 1L
        assertNull(newColdStartChecker().checkForUpdate())
        assertEquals(1, httpCalls)

        // Local LKStore version changed (e.g. user upgraded to vc2200) -> immediately re-checks!
        installedVc = 2200L
        assertNotNull(newColdStartChecker().checkForUpdate())
        assertEquals(2, httpCalls)
        assertEquals(2200L, store.lastCheckedInstalledVersionCode)

        // After full 12h with same installed version -> checks again.
        nowMs += LkStoreUpdateChecker.CHECK_INTERVAL_MS
        assertNotNull(newColdStartChecker().checkForUpdate())
        assertEquals(3, httpCalls)
    }

    @Test
    fun dedupesDismissedVersionFor24HoursAndRePromptsOnNewerOnlineVersion() {
        var nowMs = 10_000_000L
        var onlineVc = 2228L
        val store = InMemoryStoreState()

        fun newColdStartChecker(): LkStoreUpdateChecker = LkStoreUpdateChecker(
            packageLookup = { LkStoreUpdateChecker.InstalledPackage(210L, "1.0.110") },
            deviceKeyLookup = { null },
            store = store,
            httpClient = object : LkStoreUpdateChecker.HttpClient {
                override fun get(url: String, timeoutMs: Int): LkStoreUpdateChecker.HttpResponse {
                    return LkStoreUpdateChecker.HttpResponse(
                        statusCode = 200,
                        body = updateResponseJson(
                            latestVersion = "2.2.$onlineVc",
                            latestVersionCode = onlineVc,
                        ),
                    )
                }
            },
            clock = { nowMs },
            coldStartGate = AtomicBoolean(false),
            logger = {},
        )

        val firstChecker = newColdStartChecker()
        val firstPrompt = firstChecker.checkForUpdate()
        assertNotNull(firstPrompt)
        firstChecker.markDismissed(firstPrompt!!.latestVersionCode)

        // 13 hours later (past 12h check throttle, still inside 24h dismiss window) -> same version suppressed.
        nowMs += LkStoreUpdateChecker.CHECK_INTERVAL_MS + 60_000L
        assertNull(newColdStartChecker().checkForUpdate())

        // Still inside 24h dismiss window, but online publishes a higher latestVersionCode -> prompts immediately!
        onlineVc = 2229L
        // Advance past 12h throttle from previous check so network check runs.
        nowMs += LkStoreUpdateChecker.CHECK_INTERVAL_MS
        // Ensure we are testing before 24h has elapsed since dismissal by re-dismissing 2228 first.
        store.dismissedVersionCode = 2228L
        store.dismissedAtMs = nowMs - (6L * 60L * 60L * 1000L) // dismissed 6h ago
        val newerPrompt = newColdStartChecker().checkForUpdate()
        assertNotNull(newerPrompt)
        assertEquals(2229L, newerPrompt!!.latestVersionCode)

        // Dismiss 2229, then advance 24h -> same version 2229 prompts again.
        store.dismissedVersionCode = 2229L
        store.dismissedAtMs = nowMs
        nowMs += LkStoreUpdateChecker.DISMISS_INTERVAL_MS
        val after24hPrompt = newColdStartChecker().checkForUpdate()
        assertNotNull(after24hPrompt)
        assertEquals(2229L, after24hPrompt!!.latestVersionCode)
    }

    @Test
    fun skipsWhenNotFoundOrUnpublishedOrHasUpdateFalse() {
        val cases = listOf(
            Triple(false, true, true),
            Triple(true, false, true),
            Triple(true, true, false),
        )
        for ((found, published, hasUpdate) in cases) {
            val store = InMemoryStoreState()
            val checker = LkStoreUpdateChecker(
                packageLookup = { LkStoreUpdateChecker.InstalledPackage(210L, "1.0.110") },
                deviceKeyLookup = { null },
                store = store,
                httpClient = object : LkStoreUpdateChecker.HttpClient {
                    override fun get(url: String, timeoutMs: Int): LkStoreUpdateChecker.HttpResponse {
                        return LkStoreUpdateChecker.HttpResponse(
                            statusCode = 200,
                            body = updateResponseJson(
                                found = found,
                                published = published,
                                hasUpdate = hasUpdate,
                                latestVersionCode = 2228L,
                            ),
                        )
                    }
                },
                clock = { 100_000L },
                coldStartGate = AtomicBoolean(false),
                logger = {},
            )
            assertNull("Expected null for found=$found published=$published hasUpdate=$hasUpdate", checker.checkForUpdate())
        }
    }
}
