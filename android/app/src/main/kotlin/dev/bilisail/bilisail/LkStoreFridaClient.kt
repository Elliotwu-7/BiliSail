package dev.bilisail.bilisail

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dual-transport LKStore FridaHub client for BiliSail car-media integration:
 * 1) Preferred: kernel SO_PEERCRED Unix domain socket `@site.lynkco.shop.vehicle.v1`.
 * 2) Optional fallback: LKStore local HTTP API `http://127.0.0.1:39092/v1/vehicle/frida/{ensure,release}`
 *    when a paired Bearer token is configured in `lkstore_api_prefs` (`bearer_token`).
 * 3) Graceful fallback: no-ops cleanly on phones/tablets or headunits without LKStore FridaHub.
 */
internal class LkStoreFridaClient internal constructor(
    private val packageName: String,
    private val tokenProvider: () -> String,
    private val busTransport: BusTransport = DefaultBusTransport,
    private val httpTransport: HttpTransport = DefaultHttpTransport,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val assetLoader: (String) -> ByteArray?,
    private val logger: (String) -> Unit = { msg -> runCatching { Log.i(TAG, msg) } },
) {
    constructor(
        context: Context,
        busTransport: BusTransport = DefaultBusTransport,
        httpTransport: HttpTransport = DefaultHttpTransport,
        clock: () -> Long = SystemClock::elapsedRealtime,
        assetLoader: (String) -> ByteArray? = { assetPath -> loadAssetBytes(context, assetPath) },
    ) : this(
        packageName = context.packageName,
        tokenProvider = { readBearerToken(context) },
        busTransport = busTransport,
        httpTransport = httpTransport,
        clock = clock,
        assetLoader = assetLoader,
    )

    interface BusTransport {
        @Throws(IOException::class)
        fun request(jsonLine: String, timeoutMs: Int = DEFAULT_IO_TIMEOUT_MS): String
    }

    interface HttpTransport {
        @Throws(IOException::class)
        fun post(
            url: String,
            bearerToken: String,
            bodyJson: String,
            timeoutMs: Int = DEFAULT_IO_TIMEOUT_MS,
        ): String
    }

    data class EnsureOutcome(
        val usedTransport: String,
        val easReady: Boolean,
        val mcReady: Boolean,
        val xsfReady: Boolean,
    ) {
        val anyReady: Boolean get() = easReady || mcReady || xsfReady
        val allReady: Boolean get() = easReady && mcReady && xsfReady
    }

    private enum class SlotStatus {
        READY,
        ACCEPTED_NOT_READY,
        FAILED,
    }

    private val stateLock = Any()

    @Volatile
    private var nextAttemptAtMs: Long = 0L

    @Volatile
    private var activeTransport: String = ""

    @Volatile
    private var activeHttpToken: String = ""

    fun ensureIfDue(): EnsureOutcome? = synchronized(stateLock) {
        val now = clock()
        if (now < nextAttemptAtMs) return@synchronized null

        val busOutcome = tryEnsureViaUnixBus()
        if (busOutcome != null) {
            activeTransport = TRANSPORT_UNIX_BUS
            activeHttpToken = ""
            nextAttemptAtMs = now + if (busOutcome.allReady) REFRESH_READY_MS else RETRY_PARTIAL_MS
            logger(
                "FridaHub ensured via $TRANSPORT_UNIX_BUS eas=${busOutcome.easReady} mc=${busOutcome.mcReady} xsf=${busOutcome.xsfReady}",
            )
            return@synchronized busOutcome
        }

        val token = readSafeToken()
        if (token.isNotEmpty()) {
            val httpOutcome = tryEnsureViaHttpApi(token)
            if (httpOutcome != null) {
                activeTransport = TRANSPORT_HTTP_API
                activeHttpToken = token
                nextAttemptAtMs = now + if (httpOutcome.allReady) REFRESH_READY_MS else RETRY_PARTIAL_MS
                logger(
                    "FridaHub ensured via $TRANSPORT_HTTP_API eas=${httpOutcome.easReady} mc=${httpOutcome.mcReady} xsf=${httpOutcome.xsfReady}",
                )
                return@synchronized httpOutcome
            }
        }

        nextAttemptAtMs = now + UNAVAILABLE_BACKOFF_MS
        null
    }

    fun releaseAll() = synchronized(stateLock) {
        val transport = activeTransport
        if (transport.isEmpty()) return@synchronized
        val cachedHttpToken = activeHttpToken
        activeTransport = ""
        activeHttpToken = ""
        nextAttemptAtMs = 0L

        val slots = listOf(
            TARGET_MEDIACONTROL to SLOT_BILISAIL_MC,
            TARGET_XSF to SLOT_BILISAIL_XSF,
            TARGET_EAS to SLOT_EAS_AUTH_BYPASS,
        )
        if (transport == TRANSPORT_UNIX_BUS) {
            for ((target, slot) in slots) {
                runCatching {
                    val req = JSONObject()
                        .put("id", nextId.getAndIncrement())
                        .put("op", "frida_release")
                        .put("target", target)
                        .put("slot", slot)
                    busTransport.request(req.toString(), RELEASE_TIMEOUT_MS)
                }
            }
        } else if (transport == TRANSPORT_HTTP_API) {
            val token = readSafeToken().ifEmpty { cachedHttpToken }
            if (token.isNotEmpty()) {
                for ((target, slot) in slots) {
                    runCatching {
                        val body = JSONObject()
                            .put("target", target)
                            .put("slot", slot)
                        httpTransport.post(HTTP_FRIDA_RELEASE_URL, token, body.toString(), RELEASE_TIMEOUT_MS)
                    }
                }
            }
        }
    }

    private fun tryEnsureViaUnixBus(): EnsureOutcome? {
        val helloResp = runCatching {
            val hello = JSONObject()
                .put("id", nextId.getAndIncrement())
                .put("op", "hello")
                .put("client", packageName)
            JSONObject(busTransport.request(hello.toString(), HELLO_TIMEOUT_MS))
        }.getOrNull() ?: return null

        if (!helloResp.optBoolean("ok", false)) return null
        val helloData = helloResp.optJSONObject("data") ?: return null
        if (!helloData.optBoolean("canFrida", false) || !helloData.optBoolean("fridaReady", false)) {
            return null
        }

        val easStatus = ensureSlotUnix(buildEasEnsurePayload(includeOp = true))
        val mcBytes = assetLoader(ASSET_MC_SCRIPT)
        val mcStatus = if (mcBytes != null && mcBytes.isNotEmpty()) {
            ensureSlotUnix(
                buildScriptEnsurePayload(
                    includeOp = true,
                    target = TARGET_MEDIACONTROL,
                    slot = SLOT_BILISAIL_MC,
                    scriptBytes = mcBytes,
                    readyMarker = READY_MARKER_MC,
                    startCommandKey = START_CMD_MEDIACONTROL,
                ),
            )
        } else {
            SlotStatus.FAILED
        }
        val xsfBytes = assetLoader(ASSET_XSF_SCRIPT)
        val xsfStatus = if (xsfBytes != null && xsfBytes.isNotEmpty()) {
            ensureSlotUnix(
                buildScriptEnsurePayload(
                    includeOp = true,
                    target = TARGET_XSF,
                    slot = SLOT_BILISAIL_XSF,
                    scriptBytes = xsfBytes,
                    readyMarker = READY_MARKER_XSF,
                    startCommandKey = "",
                ),
            )
        } else {
            SlotStatus.FAILED
        }

        if (easStatus == SlotStatus.FAILED && mcStatus == SlotStatus.FAILED && xsfStatus == SlotStatus.FAILED) {
            return null
        }
        return EnsureOutcome(
            usedTransport = TRANSPORT_UNIX_BUS,
            easReady = easStatus == SlotStatus.READY,
            mcReady = mcStatus == SlotStatus.READY,
            xsfReady = xsfStatus == SlotStatus.READY,
        )
    }

    private fun tryEnsureViaHttpApi(token: String): EnsureOutcome? {
        val easStatus = ensureSlotHttp(token, buildEasEnsurePayload(includeOp = false))
        val mcBytes = assetLoader(ASSET_MC_SCRIPT)
        val mcStatus = if (mcBytes != null && mcBytes.isNotEmpty()) {
            ensureSlotHttp(
                token,
                buildScriptEnsurePayload(
                    includeOp = false,
                    target = TARGET_MEDIACONTROL,
                    slot = SLOT_BILISAIL_MC,
                    scriptBytes = mcBytes,
                    readyMarker = READY_MARKER_MC,
                    startCommandKey = START_CMD_MEDIACONTROL,
                ),
            )
        } else {
            SlotStatus.FAILED
        }
        val xsfBytes = assetLoader(ASSET_XSF_SCRIPT)
        val xsfStatus = if (xsfBytes != null && xsfBytes.isNotEmpty()) {
            ensureSlotHttp(
                token,
                buildScriptEnsurePayload(
                    includeOp = false,
                    target = TARGET_XSF,
                    slot = SLOT_BILISAIL_XSF,
                    scriptBytes = xsfBytes,
                    readyMarker = READY_MARKER_XSF,
                    startCommandKey = "",
                ),
            )
        } else {
            SlotStatus.FAILED
        }

        if (easStatus == SlotStatus.FAILED && mcStatus == SlotStatus.FAILED && xsfStatus == SlotStatus.FAILED) {
            return null
        }
        return EnsureOutcome(
            usedTransport = TRANSPORT_HTTP_API,
            easReady = easStatus == SlotStatus.READY,
            mcReady = mcStatus == SlotStatus.READY,
            xsfReady = xsfStatus == SlotStatus.READY,
        )
    }

    private fun ensureSlotUnix(payload: JSONObject): SlotStatus {
        return runCatching {
            val resp = JSONObject(busTransport.request(payload.toString(), ENSURE_TIMEOUT_MS))
            if (!resp.optBoolean("ok", false)) return@runCatching SlotStatus.FAILED
            if (resp.optJSONObject("data")?.optBoolean("ready", false) == true) {
                SlotStatus.READY
            } else {
                SlotStatus.ACCEPTED_NOT_READY
            }
        }.getOrDefault(SlotStatus.FAILED)
    }

    private fun ensureSlotHttp(token: String, payload: JSONObject): SlotStatus {
        return runCatching {
            val resp = JSONObject(httpTransport.post(HTTP_FRIDA_ENSURE_URL, token, payload.toString(), ENSURE_TIMEOUT_MS))
            if (resp.optInt("code", -1) != 0) return@runCatching SlotStatus.FAILED
            if (resp.optJSONObject("data")?.optBoolean("ready", false) == true) {
                SlotStatus.READY
            } else {
                SlotStatus.ACCEPTED_NOT_READY
            }
        }.getOrDefault(SlotStatus.FAILED)
    }

    private fun readSafeToken(): String = runCatching { tokenProvider().trim() }.getOrDefault("")

    companion object {
        const val SOCKET_NAME = "site.lynkco.shop.vehicle.v1"
        const val HTTP_FRIDA_ENSURE_URL = "http://127.0.0.1:39092/v1/vehicle/frida/ensure"
        const val HTTP_FRIDA_RELEASE_URL = "http://127.0.0.1:39092/v1/vehicle/frida/release"
        const val PREFS_API = "lkstore_api_prefs"
        const val KEY_BEARER_TOKEN = "bearer_token"

        const val TRANSPORT_UNIX_BUS = "lkstore_vehicle_bus"
        const val TRANSPORT_HTTP_API = "lkstore_http_api"

        const val TARGET_EAS = "com.ecarx.sdk.openapi"
        const val TARGET_MEDIACONTROL = "com.flyme.auto.mediacontrol"
        const val TARGET_XSF = "ecarx.xsf.mediacenter"

        const val SLOT_EAS_AUTH_BYPASS = "eas_auth_bypass"
        const val SLOT_BILISAIL_MC = "bilisail_mc"
        const val SLOT_BILISAIL_XSF = "bilisail_xsf"

        const val START_CMD_EAS_SERVICE = "eas_service"
        const val START_CMD_MEDIACONTROL = "mediacontrol"

        const val ASSET_MC_SCRIPT = "car_media/inject_mediacontrol_bilisail.js"
        const val ASSET_XSF_SCRIPT = "car_media/inject_xsf_session_bilisail.js"

        const val READY_MARKER_MC = "[frida][mc-source-bind] hooks ready"
        const val READY_MARKER_XSF = "[frida][xsf-safe] hooks installed"

        internal const val WAIT_MS = 8_000
        internal const val CONNECT_TIMEOUT_MS = 5_000
        internal const val HELLO_TIMEOUT_MS = 5_000
        internal const val DEFAULT_IO_TIMEOUT_MS = 10_000
        internal const val RELEASE_TIMEOUT_MS = 10_000
        // Match VehicleBusClient's waitMs + 10s budget so slow target startup / hot rebind does not time out early.
        internal const val ENSURE_TIMEOUT_MS = 20_000
        internal const val UNAVAILABLE_BACKOFF_MS = 30_000L
        internal const val RETRY_PARTIAL_MS = 45_000L
        internal const val REFRESH_READY_MS = 5 * 60_000L

        private const val TAG = "BiliSailLkStoreFrida"
        private val BASE64_TABLE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()
        private val HEX_DIGITS = "0123456789abcdef".toCharArray()
        private val nextId = AtomicInteger(1)

        internal fun buildEasEnsurePayload(includeOp: Boolean): JSONObject {
            val json = JSONObject()
            if (includeOp) {
                json.put("id", nextId.getAndIncrement())
                json.put("op", "frida_ensure")
            }
            return json
                .put("target", TARGET_EAS)
                .put("slot", SLOT_EAS_AUTH_BYPASS)
                .put("builtin", true)
                .put("mode", "persistent")
                .put("scope", "all_users")
                .put("startCommandKey", START_CMD_EAS_SERVICE)
                .put("waitMs", WAIT_MS)
        }

        internal fun buildScriptEnsurePayload(
            includeOp: Boolean,
            target: String,
            slot: String,
            scriptBytes: ByteArray,
            readyMarker: String,
            startCommandKey: String,
        ): JSONObject {
            val json = JSONObject()
            if (includeOp) {
                json.put("id", nextId.getAndIncrement())
                json.put("op", "frida_ensure")
            }
            json.put("target", target)
                .put("slot", slot)
                .put("builtin", false)
                .put("mode", "persistent")
                .put("scope", "foreground_user")
                .put("scriptB64", encodeBase64(scriptBytes))
                .put("scriptSha256", sha256Hex(scriptBytes))
                .put("readyMarker", readyMarker)
                .put("waitMs", WAIT_MS)
            if (startCommandKey.isNotEmpty()) {
                json.put("startCommandKey", startCommandKey)
            }
            return json
        }

        /** Pure-Kotlin RFC 4648 Base64 (no line wrap), compatible with API 24+ and host JVM unit tests. */
        internal fun encodeBase64(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            val out = StringBuilder(((bytes.size + 2) / 3) * 4)
            var index = 0
            while (index < bytes.size) {
                val b0 = bytes[index].toInt() and 0xFF
                val hasB1 = index + 1 < bytes.size
                val hasB2 = index + 2 < bytes.size
                val b1 = if (hasB1) bytes[index + 1].toInt() and 0xFF else 0
                val b2 = if (hasB2) bytes[index + 2].toInt() and 0xFF else 0
                val triple = (b0 shl 16) or (b1 shl 8) or b2
                out.append(BASE64_TABLE[(triple ushr 18) and 0x3F])
                out.append(BASE64_TABLE[(triple ushr 12) and 0x3F])
                out.append(if (hasB1) BASE64_TABLE[(triple ushr 6) and 0x3F] else '=')
                out.append(if (hasB2) BASE64_TABLE[triple and 0x3F] else '=')
                index += 3
            }
            return out.toString()
        }

        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val chars = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val value = digest[i].toInt() and 0xFF
                chars[i * 2] = HEX_DIGITS[value ushr 4]
                chars[i * 2 + 1] = HEX_DIGITS[value and 0x0F]
            }
            return String(chars)
        }

        private fun readBearerToken(context: Context): String {
            return runCatching {
                val prefs = context.getSharedPreferences(PREFS_API, Context.MODE_PRIVATE)
                prefs.getString(KEY_BEARER_TOKEN, "").orEmpty().trim()
            }.getOrDefault("")
        }

        private fun loadAssetBytes(context: Context, assetPath: String): ByteArray? {
            return runCatching {
                context.assets.open(assetPath).use { it.readBytes() }
            }.getOrNull()
        }

        private val DefaultBusTransport = object : BusTransport {
            override fun request(jsonLine: String, timeoutMs: Int): String {
                val socket = LocalSocket()
                try {
                    socket.connect(LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
                    socket.soTimeout = timeoutMs
                    val creds = socket.peerCredentials
                    if (creds == null || creds.uid != 0) {
                        throw IOException("untrusted vehicle bus peer uid=${creds?.uid ?: -1}")
                    }
                    val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, StandardCharsets.UTF_8))
                    val reader = BufferedReader(InputStreamReader(socket.inputStream, StandardCharsets.UTF_8))
                    writer.write(jsonLine)
                    writer.write('\n'.code)
                    writer.flush()
                    return reader.readLine() ?: throw IOException("EOF from LKStore vehicle bus")
                } finally {
                    runCatching { socket.close() }
                }
            }
        }

        private val DefaultHttpTransport = object : HttpTransport {
            override fun post(url: String, bearerToken: String, bodyJson: String, timeoutMs: Int): String {
                val conn = URL(url).openConnection() as HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = CONNECT_TIMEOUT_MS
                    conn.readTimeout = timeoutMs
                    conn.doOutput = true
                    conn.setRequestProperty("Authorization", "Bearer $bearerToken")
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.setRequestProperty("Accept", "application/json")
                    conn.outputStream.use { it.write(bodyJson.toByteArray(StandardCharsets.UTF_8)) }
                    val status = conn.responseCode
                    val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                    val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
                    if (status !in 200..299) {
                        throw IOException("HTTP $status: $body")
                    }
                    return body
                } finally {
                    conn.disconnect()
                }
            }
        }
    }
}
