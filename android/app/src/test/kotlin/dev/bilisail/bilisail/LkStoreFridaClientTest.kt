package dev.bilisail.bilisail

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64

class LkStoreFridaClientTest {

    private val fakeMcScript = "console.log('${LkStoreFridaClient.READY_MARKER_MC} [test]');\n"
        .toByteArray(StandardCharsets.UTF_8)
    private val fakeXsfScript = "console.log('${LkStoreFridaClient.READY_MARKER_XSF} [test]');\n"
        .toByteArray(StandardCharsets.UTF_8)

    private fun fakeAssets(path: String): ByteArray? = when (path) {
        LkStoreFridaClient.ASSET_MC_SCRIPT -> fakeMcScript
        LkStoreFridaClient.ASSET_XSF_SCRIPT -> fakeXsfScript
        else -> null
    }

    @Test
    fun unixBusAllReadyAndRespectsRefreshWindow() {
        var nowMs = 1_000L
        val busRequests = mutableListOf<Pair<JSONObject, Int>>()
        var httpCalls = 0

        val bus = object : LkStoreFridaClient.BusTransport {
            override fun request(jsonLine: String, timeoutMs: Int): String {
                val req = JSONObject(jsonLine)
                busRequests.add(req to timeoutMs)
                return when (req.getString("op")) {
                    "hello" -> JSONObject()
                        .put("ok", true)
                        .put(
                            "data",
                            JSONObject()
                                .put("canFrida", true)
                                .put("fridaReady", true),
                        ).toString()

                    "frida_ensure" -> JSONObject()
                        .put("ok", true)
                        .put("data", JSONObject().put("ready", true))
                        .toString()

                    else -> error("unexpected op ${req.getString("op")}")
                }
            }
        }
        val http = object : LkStoreFridaClient.HttpTransport {
            override fun post(url: String, bearerToken: String, bodyJson: String, timeoutMs: Int): String {
                httpCalls++
                error("HTTP fallback must not be used when Unix bus succeeds")
            }
        }

        val client = LkStoreFridaClient(
            packageName = "dev.bilisail.bilisail.test",
            tokenProvider = { "unused-token" },
            busTransport = bus,
            httpTransport = http,
            clock = { nowMs },
            assetLoader = ::fakeAssets,
            logger = {},
        )

        val outcome = client.ensureIfDue()
        assertNotNull(outcome)
        assertEquals(LkStoreFridaClient.TRANSPORT_UNIX_BUS, outcome!!.usedTransport)
        assertTrue(outcome.easReady)
        assertTrue(outcome.mcReady)
        assertTrue(outcome.xsfReady)
        assertTrue(outcome.allReady)
        assertEquals(0, httpCalls)
        assertEquals(4, busRequests.size)

        // Verify hello + 3 controlled slots and payload integrity.
        val (helloReq, helloTimeout) = busRequests[0]
        assertEquals("hello", helloReq.getString("op"))
        assertEquals("dev.bilisail.bilisail.test", helloReq.getString("client"))
        assertEquals(LkStoreFridaClient.HELLO_TIMEOUT_MS, helloTimeout)

        val (easReq, easTimeout) = busRequests[1]
        assertEquals("frida_ensure", easReq.getString("op"))
        assertEquals(LkStoreFridaClient.TARGET_EAS, easReq.getString("target"))
        assertEquals(LkStoreFridaClient.SLOT_EAS_AUTH_BYPASS, easReq.getString("slot"))
        assertTrue(easReq.getBoolean("builtin"))
        assertEquals("all_users", easReq.getString("scope"))
        assertEquals("persistent", easReq.getString("mode"))
        assertEquals(LkStoreFridaClient.START_CMD_EAS_SERVICE, easReq.getString("startCommandKey"))
        assertEquals(LkStoreFridaClient.ENSURE_TIMEOUT_MS, easTimeout)

        val (mcReq, _) = busRequests[2]
        assertEquals(LkStoreFridaClient.TARGET_MEDIACONTROL, mcReq.getString("target"))
        assertEquals(LkStoreFridaClient.SLOT_BILISAIL_MC, mcReq.getString("slot"))
        assertFalse(mcReq.getBoolean("builtin"))
        assertEquals("foreground_user", mcReq.getString("scope"))
        assertEquals(LkStoreFridaClient.READY_MARKER_MC, mcReq.getString("readyMarker"))
        assertEquals(LkStoreFridaClient.START_CMD_MEDIACONTROL, mcReq.getString("startCommandKey"))
        assertEquals(
            String(fakeMcScript, StandardCharsets.UTF_8),
            String(Base64.getDecoder().decode(mcReq.getString("scriptB64")), StandardCharsets.UTF_8),
        )
        assertEquals(LkStoreFridaClient.sha256Hex(fakeMcScript), mcReq.getString("scriptSha256"))

        val (xsfReq, _) = busRequests[3]
        assertEquals(LkStoreFridaClient.TARGET_XSF, xsfReq.getString("target"))
        assertEquals(LkStoreFridaClient.SLOT_BILISAIL_XSF, xsfReq.getString("slot"))
        assertFalse(xsfReq.getBoolean("builtin"))
        assertEquals("foreground_user", xsfReq.getString("scope"))
        assertEquals(LkStoreFridaClient.READY_MARKER_XSF, xsfReq.getString("readyMarker"))
        assertFalse(xsfReq.has("startCommandKey"))
        assertEquals(
            String(fakeXsfScript, StandardCharsets.UTF_8),
            String(Base64.getDecoder().decode(xsfReq.getString("scriptB64")), StandardCharsets.UTF_8),
        )
        assertEquals(LkStoreFridaClient.sha256Hex(fakeXsfScript), xsfReq.getString("scriptSha256"))

        // Within REFRESH_READY_MS (5 min), ensureIfDue() is throttled.
        nowMs += LkStoreFridaClient.REFRESH_READY_MS - 1L
        assertNull(client.ensureIfDue())
        assertEquals(4, busRequests.size)

        // At REFRESH_READY_MS, it refreshes again.
        nowMs += 1L
        val refreshed = client.ensureIfDue()
        assertNotNull(refreshed)
        assertTrue(refreshed!!.allReady)
        assertEquals(8, busRequests.size)
    }

    @Test
    fun unixBusPartialReadinessUsesPartialBackoffAndRetries() {
        var nowMs = 5_000L
        var xsfReadyNow = false
        var busCalls = 0

        val bus = object : LkStoreFridaClient.BusTransport {
            override fun request(jsonLine: String, timeoutMs: Int): String {
                busCalls++
                val req = JSONObject(jsonLine)
                return when (req.getString("op")) {
                    "hello" -> JSONObject()
                        .put("ok", true)
                        .put("data", JSONObject().put("canFrida", true).put("fridaReady", true))
                        .toString()

                    "frida_ensure" -> {
                        val slot = req.getString("slot")
                        val ready = if (slot == LkStoreFridaClient.SLOT_BILISAIL_XSF) xsfReadyNow else true
                        JSONObject()
                            .put("ok", true)
                            .put("data", JSONObject().put("ready", ready))
                            .toString()
                    }

                    else -> error("unexpected op")
                }
            }
        }
        val http = object : LkStoreFridaClient.HttpTransport {
            override fun post(url: String, bearerToken: String, bodyJson: String, timeoutMs: Int): String {
                error("HTTP must not be called on partial Unix Bus outcome")
            }
        }

        val client = LkStoreFridaClient(
            packageName = "dev.bilisail.bilisail.test",
            tokenProvider = { "" },
            busTransport = bus,
            httpTransport = http,
            clock = { nowMs },
            assetLoader = ::fakeAssets,
            logger = {},
        )

        val first = client.ensureIfDue()
        assertNotNull(first)
        assertTrue(first!!.easReady)
        assertTrue(first.mcReady)
        assertFalse(first.xsfReady)
        assertFalse(first.allReady)
        assertEquals(4, busCalls)

        // Still inside 45s partial backoff -> skipped.
        nowMs += LkStoreFridaClient.RETRY_PARTIAL_MS - 1L
        assertNull(client.ensureIfDue())
        assertEquals(4, busCalls)

        // After 45s partial backoff -> retries and reaches allReady.
        xsfReadyNow = true
        nowMs += 1L
        val second = client.ensureIfDue()
        assertNotNull(second)
        assertTrue(second!!.allReady)
        assertEquals(8, busCalls)

        // Now allReady -> 45s is no longer enough, must wait full 5m REFRESH_READY_MS.
        nowMs += LkStoreFridaClient.RETRY_PARTIAL_MS
        assertNull(client.ensureIfDue())
        assertEquals(8, busCalls)
    }

    @Test
    fun fallsBackToHttpApiWithBearerTokenWhenUnixBusUnavailable() {
        var nowMs = 10_000L
        val httpRequests = mutableListOf<Triple<String, String, JSONObject>>()

        val bus = object : LkStoreFridaClient.BusTransport {
            override fun request(jsonLine: String, timeoutMs: Int): String {
                throw IOException("ENOENT @site.lynkco.shop.vehicle.v1")
            }
        }
        val http = object : LkStoreFridaClient.HttpTransport {
            override fun post(url: String, bearerToken: String, bodyJson: String, timeoutMs: Int): String {
                val body = JSONObject(bodyJson)
                httpRequests.add(Triple(url, bearerToken, body))
                return JSONObject()
                    .put("code", 0)
                    .put("message", "ok")
                    .put("data", JSONObject().put("ready", true))
                    .toString()
            }
        }

        val client = LkStoreFridaClient(
            packageName = "dev.bilisail.bilisail",
            tokenProvider = { "  paired-bearer-secret  " },
            busTransport = bus,
            httpTransport = http,
            clock = { nowMs },
            assetLoader = ::fakeAssets,
            logger = {},
        )

        val outcome = client.ensureIfDue()
        assertNotNull(outcome)
        assertEquals(LkStoreFridaClient.TRANSPORT_HTTP_API, outcome!!.usedTransport)
        assertTrue(outcome.allReady)
        assertEquals(3, httpRequests.size)

        httpRequests.forEach { (url, token, body) ->
            assertEquals(LkStoreFridaClient.HTTP_FRIDA_ENSURE_URL, url)
            assertEquals("paired-bearer-secret", token)
            assertFalse("HTTP payload must omit NDJSON op field", body.has("op"))
            assertFalse("HTTP payload must omit NDJSON id field", body.has("id"))
        }
        assertEquals(LkStoreFridaClient.SLOT_EAS_AUTH_BYPASS, httpRequests[0].third.getString("slot"))
        assertEquals(LkStoreFridaClient.SLOT_BILISAIL_MC, httpRequests[1].third.getString("slot"))
        assertEquals(LkStoreFridaClient.SLOT_BILISAIL_XSF, httpRequests[2].third.getString("slot"))
    }

    @Test
    fun gracefullyDegradesWithBackoffWhenNoLkStoreAvailable() {
        var nowMs = 2_000L
        var busAttempts = 0
        var httpAttempts = 0

        val bus = object : LkStoreFridaClient.BusTransport {
            override fun request(jsonLine: String, timeoutMs: Int): String {
                busAttempts++
                throw IOException("Connection refused")
            }
        }
        val http = object : LkStoreFridaClient.HttpTransport {
            override fun post(url: String, bearerToken: String, bodyJson: String, timeoutMs: Int): String {
                httpAttempts++
                throw IOException("Connection refused 127.0.0.1:39092")
            }
        }

        // Case 1: No token configured (typical phone/tablet without LKStore).
        val noTokenClient = LkStoreFridaClient(
            packageName = "dev.bilisail.bilisail",
            tokenProvider = { "" },
            busTransport = bus,
            httpTransport = http,
            clock = { nowMs },
            assetLoader = ::fakeAssets,
            logger = {},
        )

        assertNull(noTokenClient.ensureIfDue())
        assertEquals(1, busAttempts)
        assertEquals(0, httpAttempts)

        // Backed off for 30s.
        nowMs += LkStoreFridaClient.UNAVAILABLE_BACKOFF_MS - 1L
        assertNull(noTokenClient.ensureIfDue())
        assertEquals(1, busAttempts)

        // Retries at 30s boundary.
        nowMs += 1L
        assertNull(noTokenClient.ensureIfDue())
        assertEquals(2, busAttempts)
        assertEquals(0, httpAttempts)

        // releaseAll() is a clean no-op when no transport ever became active.
        noTokenClient.releaseAll()
        assertEquals(2, busAttempts)
        assertEquals(0, httpAttempts)

        // Case 2: Token exists but HTTP :39092 is also down / unauthorized.
        val tokenClient = LkStoreFridaClient(
            packageName = "dev.bilisail.bilisail",
            tokenProvider = { "stale-token" },
            busTransport = bus,
            httpTransport = http,
            clock = { nowMs },
            assetLoader = ::fakeAssets,
            logger = {},
        )
        assertNull(tokenClient.ensureIfDue())
        assertEquals(3, busAttempts)
        assertEquals(3, httpAttempts)

        // releaseAll() stays no-op because HTTP failed.
        tokenClient.releaseAll()
        assertEquals(3, httpAttempts)
    }

    @Test
    fun releaseAllReleasesUnixBusSlotsAndResetsBackoff() {
        var nowMs = 1_000L
        val releasedSlots = mutableListOf<Pair<String, String>>()

        val bus = object : LkStoreFridaClient.BusTransport {
            override fun request(jsonLine: String, timeoutMs: Int): String {
                val req = JSONObject(jsonLine)
                return when (req.getString("op")) {
                    "hello" -> JSONObject()
                        .put("ok", true)
                        .put("data", JSONObject().put("canFrida", true).put("fridaReady", true))
                        .toString()

                    "frida_ensure" -> JSONObject()
                        .put("ok", true)
                        .put("data", JSONObject().put("ready", true))
                        .toString()

                    "frida_release" -> {
                        releasedSlots.add(req.getString("target") to req.getString("slot"))
                        JSONObject()
                            .put("ok", true)
                            .put("data", JSONObject().put("released", true))
                            .toString()
                    }

                    else -> error("unexpected op")
                }
            }
        }
        val http = object : LkStoreFridaClient.HttpTransport {
            override fun post(url: String, bearerToken: String, bodyJson: String, timeoutMs: Int): String {
                error("HTTP should not be invoked")
            }
        }

        val client = LkStoreFridaClient(
            packageName = "dev.bilisail.bilisail.test",
            tokenProvider = { "" },
            busTransport = bus,
            httpTransport = http,
            clock = { nowMs },
            assetLoader = ::fakeAssets,
            logger = {},
        )

        assertNotNull(client.ensureIfDue())
        client.releaseAll()

        assertEquals(
            listOf(
                LkStoreFridaClient.TARGET_MEDIACONTROL to LkStoreFridaClient.SLOT_BILISAIL_MC,
                LkStoreFridaClient.TARGET_XSF to LkStoreFridaClient.SLOT_BILISAIL_XSF,
                LkStoreFridaClient.TARGET_EAS to LkStoreFridaClient.SLOT_EAS_AUTH_BYPASS,
            ),
            releasedSlots,
        )

        // Second releaseAll() is idempotent.
        client.releaseAll()
        assertEquals(3, releasedSlots.size)

        // Backoff was reset on releaseAll(), so immediate re-ensure works (hot rebind).
        val rebound = client.ensureIfDue()
        assertNotNull(rebound)
        assertTrue(rebound!!.allReady)
    }

    @Test
    fun releaseAllReleasesHttpSlotsEvenIfOneFailsOrPrefsCleared() {
        var token = "ephemeral-token"
        val released = mutableListOf<Triple<String, String, String>>()
        var releaseCount = 0

        val bus = object : LkStoreFridaClient.BusTransport {
            override fun request(jsonLine: String, timeoutMs: Int): String {
                throw IOException("bus unavailable")
            }
        }
        val http = object : LkStoreFridaClient.HttpTransport {
            override fun post(url: String, bearerToken: String, bodyJson: String, timeoutMs: Int): String {
                val body = JSONObject(bodyJson)
                if (url == LkStoreFridaClient.HTTP_FRIDA_ENSURE_URL) {
                    return JSONObject()
                        .put("code", 0)
                        .put("data", JSONObject().put("ready", true))
                        .toString()
                }
                assertEquals(LkStoreFridaClient.HTTP_FRIDA_RELEASE_URL, url)
                releaseCount++
                released.add(Triple(bearerToken, body.getString("target"), body.getString("slot")))
                if (releaseCount == 1) {
                    throw IOException("transient error on first release")
                }
                return JSONObject()
                    .put("code", 0)
                    .put("data", JSONObject().put("released", true))
                    .toString()
            }
        }

        val client = LkStoreFridaClient(
            packageName = "dev.bilisail.bilisail.test",
            tokenProvider = { token },
            busTransport = bus,
            httpTransport = http,
            clock = { 100L },
            assetLoader = ::fakeAssets,
            logger = {},
        )

        val outcome = client.ensureIfDue()
        assertNotNull(outcome)
        assertEquals(LkStoreFridaClient.TRANSPORT_HTTP_API, outcome!!.usedTransport)

        // Even if prefs token is cleared before shutdown, cached activeHttpToken releases all 3 slots.
        token = ""
        client.releaseAll()

        assertEquals(3, released.size)
        assertEquals(
            listOf(
                Triple("ephemeral-token", LkStoreFridaClient.TARGET_MEDIACONTROL, LkStoreFridaClient.SLOT_BILISAIL_MC),
                Triple("ephemeral-token", LkStoreFridaClient.TARGET_XSF, LkStoreFridaClient.SLOT_BILISAIL_XSF),
                Triple("ephemeral-token", LkStoreFridaClient.TARGET_EAS, LkStoreFridaClient.SLOT_EAS_AUTH_BYPASS),
            ),
            released,
        )
    }

    @Test
    fun bundledFridaAssetsMatchReadyMarkersAndAllowHotRebind() {
        val assetRoot = findAssetRoot()
        val mcFile = File(assetRoot, LkStoreFridaClient.ASSET_MC_SCRIPT)
        val xsfFile = File(assetRoot, LkStoreFridaClient.ASSET_XSF_SCRIPT)
        assertTrue("Missing asset: ${mcFile.absolutePath}", mcFile.isFile)
        assertTrue("Missing asset: ${xsfFile.absolutePath}", xsfFile.isFile)

        val mcBytes = mcFile.readBytes()
        val xsfBytes = xsfFile.readBytes()
        val mcText = String(mcBytes, StandardCharsets.UTF_8)
        val xsfText = String(xsfBytes, StandardCharsets.UTF_8)

        // Size must stay well under FridaHub's 384 KB script limit and 512 KB bus NDJSON limit.
        assertTrue("MC script too large: ${mcBytes.size}", mcBytes.size in 1..(384 * 1024))
        assertTrue("XSF script too large: ${xsfBytes.size}", xsfBytes.size in 1..(384 * 1024))
        assertTrue(LkStoreFridaClient.encodeBase64(mcBytes).length < 480 * 1024)
        assertTrue(LkStoreFridaClient.encodeBase64(xsfBytes).length < 480 * 1024)

        // Ready markers emitted by scripts must match client's expected readyMarker prefixes.
        assertTrue(
            "MC script must log READY_MARKER_MC",
            mcText.contains("hooks ready") && mcText.contains("[frida][mc-source-bind]"),
        )
        assertTrue(
            "XSF script must log READY_MARKER_XSF",
            xsfText.contains(LkStoreFridaClient.READY_MARKER_XSF),
        )

        // Scripts must NOT skip hooks on hot rebind via on-disk PID marker.
        assertFalse(
            "MC script must not skip hooks via stale on-disk PID guard",
            mcText.contains("duplicate instance skipped"),
        )
        assertFalse(
            "XSF script must not skip hooks via stale on-disk PID guard",
            xsfText.contains("duplicate instance skipped"),
        )

        // Periodic steady-state watchdog logs must be deduplicated (>= 300000ms) instead of spamming every 2.5s tick.
        assertTrue(
            "MC script must define WATCHDOG_STEADY_LOG_INTERVAL_MS = 300000",
            mcText.contains("WATCHDOG_STEADY_LOG_INTERVAL_MS = 300000"),
        )
        assertTrue(
            "MC script must deduplicate watchdog idle log via logWatchdogSteady",
            mcText.contains("logWatchdogSteady('watchdog idle "),
        )
        assertTrue(
            "MC script must deduplicate watchdog yield foreign log via logWatchdogSteady",
            mcText.contains("logWatchdogSteady('watchdog yield foreign "),
        )
        assertFalse(
            "MC script must not spam watchdog idle through short-window thrLog",
            mcText.contains("thrLog('watchdog idle "),
        )
        assertFalse(
            "MC script must not spam watchdog yield foreign through short-window thrLog",
            mcText.contains("thrLog('watchdog yield foreign "),
        )
    }

    private fun findAssetRoot(): File {
        val candidates = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
            File("android/app/src/main/assets"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate android/app/src/main/assets from ${File(".").absolutePath}")
    }
}
