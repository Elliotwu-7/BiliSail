package dev.bilisail.bilisail

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Bridges BiliSail's active playback session to E371 XSF/MediaControl car hosts
 * via atomic xsf_payload.json handoffs, LKStore FridaHub slots, and explicit
 * car control broadcasts (`dev.bilisail.bilisail.car.CONTROL`).
 *
 * Standard Android MediaSession and `MEDIA_BUTTON` handling are owned
 * exclusively by upstream `audio_service` (`AudioServiceMediaControls`) so
 * there is never a competing MediaSession or duplicate media-button dispatch.
 */
class CarMediaBridge(private val context: Context, messenger: BinaryMessenger) {
    private val channel = MethodChannel(messenger, CHANNEL)
    private var closed = false
    @Volatile
    private var rootBridgeRetryAfterMs: Long = 0L
    private val payloadQueue = CarMediaTaskQueue(
        Executors.newSingleThreadExecutor { task -> Thread(task, "bilisail.car-media") },
    ) { error -> Log.w(TAG, "Payload update failed: ${error.javaClass.simpleName}") }
    // Keep FridaHub IPC off the payload writer thread so slow target startup or
    // hot rebind never stalls atomic xsf_payload.json handoffs or close cleanup.
    private val fridaQueue = CarMediaTaskQueue(
        Executors.newSingleThreadExecutor { task -> Thread(task, "bilisail.lkstore-frida") },
    ) { error -> Log.w(TAG, "FridaHub update failed: ${error.javaClass.simpleName}") }
    private val lkStoreFridaClient = LkStoreFridaClient(context.applicationContext)
    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == CarMediaButtonReceiver.ACTION_CAR_COMMAND_AVAILABLE) {
                channel.invokeMethod("pending", CarMediaButtonReceiver.takePending(context))
            }
        }
    }

    init {
        channel.setMethodCallHandler(::call)
        val filter = IntentFilter(CarMediaButtonReceiver.ACTION_CAR_COMMAND_AVAILABLE)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(commandReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(commandReceiver, filter)
        }
    }

    private fun call(call: MethodCall, result: MethodChannel.Result) {
        if (closed) {
            result.error("closed", "车机媒体桥已关闭", null)
            return
        }
        when (call.method) {
            "initialize" -> {
                fridaQueue.submit { lkStoreFridaClient.ensureIfDue() }
                result.success(CarMediaButtonReceiver.takePending(context))
            }
            "setMetadata", "setPlaybackState" -> {
                // Standard Android MediaSession is managed by audio_service.
                result.success(null)
            }
            "setXsfPayload" -> {
                val values = (call.arguments as? Map<*, *>)?.toMap()
                payloadQueue.submit { writeXsfPayload(values) }
                fridaQueue.submit { lkStoreFridaClient.ensureIfDue() }
                result.success(null)
            }
            "clear" -> {
                payloadQueue.submit { clearXsfPayload() }
                result.success(null)
            }
            else -> result.notImplemented()
        }
    }

    /**
     * Writes the small, app-owned handoff consumed by the optional Flyme/XSF
     * bridge. The primary file stays under this app's cache directory; an
     * optional copy is also written to externalCacheDir (no root required) and
     * mirrored to /data/local/tmp/wyyyy_frida when direct write or `su` works.
     */
    private fun writeXsfPayload(values: Map<*, *>?) {
        val payload = JSONObject()
        values.orEmpty().forEach { (key, value) ->
            if (key == null || value == null) return@forEach
            when (value) {
                is Boolean -> payload.put(key.toString(), value)
                is Number -> payload.put(key.toString(), value)
                else -> payload.put(key.toString(), value.toString())
            }
        }
        // The package identity comes from the installed APK, so the same
        // bridge works for the development and production application IDs.
        payload.put("packageName", context.packageName)
        if (!payload.has("queueId")) {
            payload.put("queueId", context.packageName + ":queue")
        }
        val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8)
        val target = writeAtomicPayload(File(context.cacheDir, "car_media"), "xsf_payload.json", payloadBytes)
        // Best-effort app external cache mirror so non-root hosts/adapters can
        // read the payload even when `su` is unavailable to the client app.
        runCatching {
            val externalBase = context.externalCacheDir ?: return@runCatching
            writeAtomicPayload(File(externalBase, "car_media"), "xsf_payload.json", payloadBytes)
        }
        runCatching {
            mirrorPayloadForRootBridge(target, payloadBytes)
        }
    }

    private fun writeAtomicPayload(directory: File, fileName: String, payloadBytes: ByteArray): File {
        if (!directory.exists()) directory.mkdirs()
        val target = File(directory, fileName)
        val atomic = AtomicFile(target)
        val stream = atomic.startWrite()
        try {
            stream.write(payloadBytes)
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
        runCatching { target.setReadable(true, false) }
        return target
    }

    /**
     * XSF and MediaControl run under different UIDs and may not traverse the
     * app-private cache directory. First try a direct atomic write when the
     * shared /data/local/tmp/wyyyy_frida directory is already writable; if DAC
     * or SELinux blocks it, fall back to `su` with a 30s backoff so non-root
     * phones/tablets or unprivileged car apps degrade cleanly without blocking.
     */
    private fun mirrorPayloadForRootBridge(target: File, payloadBytes: ByteArray) {
        val dirFile = File(BRIDGE_DIR)
        if (tryDirectMirrorWrite(dirFile, payloadBytes)) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now < rootBridgeRetryAfterMs) return
        val temporary = "$BRIDGE_DIR/${context.packageName}.payload.tmp"
        val mirror = "$BRIDGE_DIR/bilisail_payload.json"
        val command = "mkdir -p ${shellQuote(BRIDGE_DIR)} && chmod 755 ${shellQuote(BRIDGE_DIR)} && " +
            "cp ${shellQuote(target.absolutePath)} ${shellQuote(temporary)} && " +
            "chmod 644 ${shellQuote(temporary)} && " +
            "mv ${shellQuote(temporary)} ${shellQuote(mirror)}"
        val ok = runRootCommand(command)
        if (!ok) {
            rootBridgeRetryAfterMs = now + ROOT_BRIDGE_BACKOFF_MS
        }
    }

    private fun tryDirectMirrorWrite(directory: File, payloadBytes: ByteArray): Boolean {
        return runCatching {
            if (!directory.exists() && !directory.mkdirs()) return@runCatching false
            val temp = File(directory, "${context.packageName}.payload.tmp")
            val mirror = File(directory, "bilisail_payload.json")
            temp.writeBytes(payloadBytes)
            runCatching { temp.setReadable(true, false) }
            if (temp.renameTo(mirror)) {
                runCatching { mirror.setReadable(true, false) }
                true
            } else {
                runCatching { temp.delete() }
                false
            }
        }.getOrDefault(false)
    }

    private fun tryDirectMirrorClear(ownerToken: String): Boolean {
        return runCatching {
            val directory = File(BRIDGE_DIR)
            val temp = File(directory, "${context.packageName}.payload.tmp")
            if (temp.exists()) temp.delete()
            val mirror = File(directory, "bilisail_payload.json")
            if (!mirror.exists()) return@runCatching true
            val content = mirror.readText(Charsets.UTF_8)
            if (!content.contains(ownerToken)) return@runCatching true
            mirror.delete()
        }.getOrDefault(false)
    }

    private fun runRootCommand(command: String): Boolean {
        return runCatching {
            val process = Runtime.getRuntime().exec(arrayOf("su", "0", "sh", "-c", command))
            try {
                runCatching { process.outputStream.close() }
                if (Build.VERSION.SDK_INT >= 26) {
                    val finished = process.waitFor(ROOT_CMD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    finished && process.exitValue() == 0
                } else {
                    val deadline = SystemClock.elapsedRealtime() + ROOT_CMD_TIMEOUT_MS
                    while (SystemClock.elapsedRealtime() < deadline) {
                        try {
                            return@runCatching process.exitValue() == 0
                        } catch (_: IllegalThreadStateException) {
                            Thread.sleep(20)
                        }
                    }
                    false
                }
            } finally {
                if (Build.VERSION.SDK_INT >= 26) {
                    process.destroyForcibly()
                } else {
                    process.destroy()
                }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
            }
        }.getOrDefault(false)
    }

    private fun clearXsfPayload() {
        clearPayloadDirectory(File(context.cacheDir, "car_media"))
        runCatching {
            val externalBase = context.externalCacheDir ?: return@runCatching
            clearPayloadDirectory(File(externalBase, "car_media"))
        }
        val owner = "\"packageName\":\"${context.packageName}\""
        if (tryDirectMirrorClear(owner)) return
        val now = SystemClock.elapsedRealtime()
        if (now < rootBridgeRetryAfterMs) return
        val mirror = "$BRIDGE_DIR/bilisail_payload.json"
        val temporary = "$BRIDGE_DIR/${context.packageName}.payload.tmp"
        val ok = runRootCommand(
            "if grep -Fq ${shellQuote(owner)} ${shellQuote(mirror)} 2>/dev/null; then rm -f ${shellQuote(mirror)}; fi; " +
                "rm -f ${shellQuote(temporary)}",
        )
        if (!ok) {
            rootBridgeRetryAfterMs = now + ROOT_BRIDGE_BACKOFF_MS
        }
    }

    private fun clearPayloadDirectory(directory: File) {
        File(directory, "xsf_payload.json.tmp").delete()
        val target = File(directory, "xsf_payload.json")
        AtomicFile(target).delete()
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\"'\"'")}'"

    fun close() {
        if (closed) return
        closed = true
        runCatching { context.unregisterReceiver(commandReceiver) }
        channel.setMethodCallHandler(null)
        payloadQueue.close { clearXsfPayload() }
        fridaQueue.close { lkStoreFridaClient.releaseAll() }
    }

    companion object {
        const val CHANNEL = "dev.bilisail/car_media"
        private const val TAG = "BiliSailCarMedia"
        private const val BRIDGE_DIR = "/data/local/tmp/wyyyy_frida"
        private const val ROOT_BRIDGE_BACKOFF_MS = 30_000L
        private const val ROOT_CMD_TIMEOUT_MS = 1_500L
    }
}
