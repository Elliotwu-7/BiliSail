package dev.bilisail.bilisail

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Checks LKStore's online update endpoint for `site.lynkco.shop` updates when
 * LKStore is installed on the device (e.g. Lynk & Co FlymeAuto headunits).
 *
 * Non-headunit phones/tablets without `site.lynkco.shop` installed are skipped
 * silently before any network, ContentProvider, or SharedPreferences I/O.
 * This checker never downloads or silently installs APKs.
 */
internal class LkStoreUpdateChecker internal constructor(
    private val packageLookup: () -> InstalledPackage?,
    private val deviceKeyLookup: () -> String?,
    private val store: StoreState,
    private val httpClient: HttpClient = DefaultHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val coldStartGate: AtomicBoolean = processColdStartAttempted,
    private val logger: (String) -> Unit = { msg -> runCatching { Log.i(TAG, msg) } },
) {
    constructor(context: Context) : this(
        packageLookup = { queryInstalledLkStore(context.applicationContext) },
        deviceKeyLookup = { queryLkStoreDeviceKey(context.applicationContext) },
        store = SharedPreferencesStoreState(context.applicationContext),
    )

    data class InstalledPackage(
        val versionCode: Long,
        val versionName: String,
    )

    data class UpdatePrompt(
        val installedVersionCode: Long,
        val installedVersionName: String,
        val latestVersionCode: Long,
        val latestVersionName: String,
        val releaseNotes: String,
    )

    data class HttpResponse(
        val statusCode: Int,
        val body: String,
    )

    interface HttpClient {
        @Throws(IOException::class)
        fun get(url: String, timeoutMs: Int): HttpResponse
    }

    interface StoreState {
        var lastCheckedAtMs: Long
        var lastCheckedInstalledVersionCode: Long
        var dismissedVersionCode: Long
        var dismissedAtMs: Long
    }

    private class SharedPreferencesStoreState(context: Context) : StoreState {
        private val prefs by lazy {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }

        override var lastCheckedAtMs: Long
            get() = prefs.getLong(KEY_LAST_CHECKED_AT_MS, 0L)
            set(value) {
                prefs.edit().putLong(KEY_LAST_CHECKED_AT_MS, value).apply()
            }

        override var lastCheckedInstalledVersionCode: Long
            get() = prefs.getLong(KEY_LAST_CHECKED_INSTALLED_VC, 0L)
            set(value) {
                prefs.edit().putLong(KEY_LAST_CHECKED_INSTALLED_VC, value).apply()
            }

        override var dismissedVersionCode: Long
            get() = prefs.getLong(KEY_DISMISSED_VERSION_CODE, 0L)
            set(value) {
                prefs.edit().putLong(KEY_DISMISSED_VERSION_CODE, value).apply()
            }

        override var dismissedAtMs: Long
            get() = prefs.getLong(KEY_DISMISSED_AT_MS, 0L)
            set(value) {
                prefs.edit().putLong(KEY_DISMISSED_AT_MS, value).apply()
            }
    }

    /**
     * Runs a synchronous check (must be called off the main thread).
     * Returns an [UpdatePrompt] only when LKStore is installed, a strictly newer
     * published online version exists, and throttle/dedupe rules allow prompting.
     */
    fun checkForUpdate(): UpdatePrompt? = runCatching {
        // Never disturb regular phones/tablets where LKStore is not installed.
        val installed = packageLookup() ?: return@runCatching null
        if (installed.versionCode <= 0L) return@runCatching null

        // At most one automatic check per process cold start.
        if (!coldStartGate.compareAndSet(false, true)) return@runCatching null

        val now = clock()
        if (shouldThrottleCheck(now, installed.versionCode)) {
            return@runCatching null
        }

        val deviceKey = runCatching { deviceKeyLookup() }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != PLACEHOLDER_DEVICE_KEY }

        val response = fetchWithIoFallback(installed.versionCode, deviceKey) ?: return@runCatching null
        if (response.statusCode !in 200..299) {
            return@runCatching null
        }

        val root = runCatching { JSONObject(response.body) }.getOrNull() ?: return@runCatching null
        if (root.optInt("code", -1) != 0) {
            return@runCatching null
        }
        val data = root.optJSONObject("data") ?: return@runCatching null

        // Record successful business check only after a valid code==0 response.
        store.lastCheckedAtMs = now
        store.lastCheckedInstalledVersionCode = installed.versionCode

        val found = data.optBoolean("found", false)
        val published = data.optBoolean("published", false)
        val hasUpdate = data.optBoolean("hasUpdate", false)
        val latestVersionCode = data.optLong("latestVersionCode", 0L)
        val latestVersionName = data.optString("latestVersion", "").trim()
        val releaseNotes = data.optString("releaseNotes", "").trim()

        // Strict anti-false-positive guard: local newer builds (e.g. vc2227 > vc210) never prompt.
        if (!found || !published || !hasUpdate || latestVersionCode <= 0L || latestVersionCode <= installed.versionCode) {
            return@runCatching null
        }

        if (isDismissed(now, latestVersionCode)) {
            return@runCatching null
        }

        logger(
            "LKStore update available: installed=${installed.versionName}(vc${installed.versionCode}) -> " +
                "latest=$latestVersionName(vc$latestVersionCode)",
        )
        UpdatePrompt(
            installedVersionCode = installed.versionCode,
            installedVersionName = installed.versionName,
            latestVersionCode = latestVersionCode,
            latestVersionName = latestVersionName,
            releaseNotes = releaseNotes,
        )
    }.getOrNull()

    fun markDismissed(latestVersionCode: Long) {
        if (latestVersionCode <= 0L) return
        runCatching {
            store.dismissedVersionCode = latestVersionCode
            store.dismissedAtMs = clock()
        }
    }

    private fun shouldThrottleCheck(nowMs: Long, installedVersionCode: Long): Boolean {
        val lastInstalledVc = store.lastCheckedInstalledVersionCode
        val lastCheckedAt = store.lastCheckedAtMs
        if (lastInstalledVc != installedVersionCode) return false
        if (lastCheckedAt <= 0L || nowMs < lastCheckedAt) return false
        return (nowMs - lastCheckedAt) < CHECK_INTERVAL_MS
    }

    private fun isDismissed(nowMs: Long, latestVersionCode: Long): Boolean {
        val dismissedVc = store.dismissedVersionCode
        val dismissedAt = store.dismissedAtMs
        if (dismissedVc <= 0L || latestVersionCode > dismissedVc) return false
        if (dismissedAt <= 0L || nowMs < dismissedAt) return false
        return (nowMs - dismissedAt) < DISMISS_INTERVAL_MS
    }

    /**
     * Fetches the primary endpoint and falls back to the secondary domain ONLY on
     * transport-level [IOException] (DNS/connect/timeout/TLS). HTTP 4xx/5xx responses
     * are returned directly without retrying the fallback domain.
     */
    private fun fetchWithIoFallback(installedVersionCode: Long, deviceKey: String?): HttpResponse? {
        val primaryUrl = buildCheckUrl(PRIMARY_BASE_URL, installedVersionCode, deviceKey)
        return try {
            httpClient.get(primaryUrl, HTTP_TIMEOUT_MS)
        } catch (_: IOException) {
            val fallbackUrl = buildCheckUrl(FALLBACK_BASE_URL, installedVersionCode, deviceKey)
            try {
                httpClient.get(fallbackUrl, HTTP_TIMEOUT_MS)
            } catch (_: IOException) {
                null
            }
        }
    }

    companion object {
        const val LKSTORE_PACKAGE = "site.lynkco.shop"
        const val IDENTITY_AUTHORITY = "site.lynkco.shop.identity"
        const val IDENTITY_URI = "content://$IDENTITY_AUTHORITY/device"
        const val COLUMN_DEVICE_KEY = "deviceKey"
        const val CHANNEL_PRODUCTION = "production"

        const val PRIMARY_BASE_URL = "https://shop.lynkco.store"
        const val FALLBACK_BASE_URL = "https://lynkco.store"
        const val UPDATE_CHECK_PATH = "/api/update/check"

        const val PREFS_NAME = "lkstore_store_update_prompt"
        const val KEY_LAST_CHECKED_AT_MS = "last_checked_at_ms"
        const val KEY_LAST_CHECKED_INSTALLED_VC = "last_checked_installed_version_code"
        const val KEY_DISMISSED_VERSION_CODE = "dismissed_version_code"
        const val KEY_DISMISSED_AT_MS = "dismissed_at_ms"

        const val EXTRA_OPEN_UPDATE = "lkstore_open_update"
        const val EXTRA_SOURCE_PACKAGE = "lkstore_source_package"

        internal const val HTTP_TIMEOUT_MS = 8_000
        internal const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L
        internal const val DISMISS_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private const val PLACEHOLDER_DEVICE_KEY = "lkstore-device"
        private const val MAX_RELEASE_NOTES_CHARS = 1_000
        private const val TAG = "BiliSailLkStoreUpdate"

        private val processColdStartAttempted = AtomicBoolean(false)

        internal fun buildCheckUrl(
            baseUrl: String,
            installedVersionCode: Long,
            deviceKey: String?,
        ): String {
            val sb = StringBuilder(baseUrl.trimEnd('/'))
                .append(UPDATE_CHECK_PATH)
                .append("?packageName=").append(URLEncoder.encode(LKSTORE_PACKAGE, StandardCharsets.UTF_8.name()))
                .append("&versionCode=").append(installedVersionCode.coerceAtLeast(0L))
                .append("&channel=").append(CHANNEL_PRODUCTION)
            val cleanDeviceKey = deviceKey?.trim().orEmpty()
            if (cleanDeviceKey.isNotEmpty() && cleanDeviceKey != PLACEHOLDER_DEVICE_KEY) {
                sb.append("&deviceKey=").append(URLEncoder.encode(cleanDeviceKey, StandardCharsets.UTF_8.name()))
            }
            return sb.toString()
        }

        internal fun buildDialogMessage(prompt: UpdatePrompt): String {
            val currentLabel = formatVersionLabel(prompt.installedVersionName, prompt.installedVersionCode)
            val latestLabel = formatVersionLabel(prompt.latestVersionName, prompt.latestVersionCode)
            val sb = StringBuilder()
                .append("当前版本：").append(currentLabel).append('\n')
                .append("最新版本：").append(latestLabel).append('\n')
                .append('\n')
                .append("建议更新 LKStore 以获得更稳定的车机服务与媒体联动体验。")
            val notes = prompt.releaseNotes.trim()
            if (notes.isNotEmpty()) {
                val boundedNotes = if (notes.length > MAX_RELEASE_NOTES_CHARS) {
                    notes.substring(0, MAX_RELEASE_NOTES_CHARS).trimEnd() + "…"
                } else {
                    notes
                }
                sb.append("\n\n更新日志：\n").append(boundedNotes)
            }
            return sb.toString()
        }

        private fun formatVersionLabel(versionName: String, versionCode: Long): String {
            val trimmed = versionName.trim()
            return if (trimmed.isNotEmpty()) "$trimmed (vc$versionCode)" else "vc$versionCode"
        }

        fun showUpdateDialog(
            activity: Activity,
            prompt: UpdatePrompt,
            onDismissedLater: (Long) -> Unit,
        ): AlertDialog? {
            if (activity.isFinishing || activity.isDestroyed) return null
            val isNight = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val themeRes = if (isNight) {
                android.R.style.Theme_DeviceDefault_Dialog_Alert
            } else {
                android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
            }
            return runCatching {
                AlertDialog.Builder(activity, themeRes)
                    .setTitle("发现 LKStore 新版本")
                    .setMessage(buildDialogMessage(prompt))
                    .setCancelable(true)
                    .setPositiveButton("前往 LKStore 更新") { _, _ ->
                        openLkStoreForUpdate(activity)
                    }
                    .setNegativeButton("稍后再说") { _, _ ->
                        onDismissedLater(prompt.latestVersionCode)
                    }
                    .show()
            }.getOrNull()
        }

        fun openLkStoreForUpdate(activity: Activity) {
            val launchIntent = runCatching {
                activity.packageManager.getLaunchIntentForPackage(LKSTORE_PACKAGE)
            }.getOrNull()
            if (launchIntent != null) {
                launchIntent.putExtra(EXTRA_OPEN_UPDATE, true)
                launchIntent.putExtra(EXTRA_SOURCE_PACKAGE, activity.packageName)
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val started = runCatching {
                    activity.startActivity(launchIntent)
                    true
                }.getOrDefault(false)
                if (started) return
            }
            runCatching {
                val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse(PRIMARY_BASE_URL))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                activity.startActivity(browserIntent)
            }
        }

        private fun queryInstalledLkStore(context: Context): InstalledPackage? {
            return runCatching {
                val pm = context.packageManager
                val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(LKSTORE_PACKAGE, PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(LKSTORE_PACKAGE, 0)
                }
                val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    info.versionCode.toLong()
                }
                InstalledPackage(versionCode = vc, versionName = info.versionName.orEmpty())
            }.getOrNull()
        }

        private fun queryLkStoreDeviceKey(context: Context): String? {
            return runCatching {
                context.contentResolver.query(
                    Uri.parse(IDENTITY_URI),
                    arrayOf(COLUMN_DEVICE_KEY),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val colIndex = cursor.getColumnIndex(COLUMN_DEVICE_KEY)
                    if (colIndex < 0) return@use null
                    cursor.getString(colIndex)?.trim()?.takeIf { it.isNotEmpty() && it != PLACEHOLDER_DEVICE_KEY }
                }
            }.getOrNull()
        }

        private val DefaultHttpClient = object : HttpClient {
            override fun get(url: String, timeoutMs: Int): HttpResponse {
                val connection = URL(url).openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "GET"
                    connection.connectTimeout = timeoutMs
                    connection.readTimeout = timeoutMs
                    connection.setRequestProperty("Accept", "application/json")
                    val status = connection.responseCode
                    val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                    val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
                    return HttpResponse(statusCode = status, body = body)
                } finally {
                    connection.disconnect()
                }
            }
        }
    }
}
