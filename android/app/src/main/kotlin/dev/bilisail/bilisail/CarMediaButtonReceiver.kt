package dev.bilisail.bilisail

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONArray

/**
 * Receives explicit E371 car control broadcasts (`dev.bilisail.bilisail.car.CONTROL`)
 * sent by the XSF/MediaControl bridge.
 *
 * Standard Android `ACTION_MEDIA_BUTTON` events are handled exclusively by
 * upstream `com.ryanheise.audioservice.MediaButtonReceiver` to avoid competing
 * receivers or duplicate dispatches.
 *
 * The command is persisted in a bounded queue before notifying the Flutter
 * bridge so cold process launches do not lose pending steering-wheel actions.
 */
class CarMediaButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val command = when (intent.action) {
            ACTION_CAR_CONTROL -> intent.getStringExtra(EXTRA_COMMAND)
            else -> null
        } ?: return
        enqueue(context, command)
        context.sendBroadcast(
            Intent(ACTION_CAR_COMMAND_AVAILABLE).setPackage(context.packageName),
        )
        // A visible BiliSail task can be resumed directly. On Android versions
        // that block background activity starts, the command remains persisted
        // and is drained on the next normal app launch.
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }

    companion object {
        const val ACTION_CAR_CONTROL = "dev.bilisail.bilisail.car.CONTROL"
        const val ACTION_CAR_COMMAND_AVAILABLE = "dev.bilisail.bilisail.car.COMMAND_AVAILABLE"
        const val EXTRA_COMMAND = "cmd"
        private const val PREFS = "car_media_v1"
        private const val QUEUE = "pending_commands"
        private const val MAX_PENDING = 32

        private fun enqueue(context: Context, command: String) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val old = runCatching { JSONArray(prefs.getString(QUEUE, "[]")) }
                .getOrElse { JSONArray() }
            val next = JSONArray()
            val start = (old.length() - MAX_PENDING + 1).coerceAtLeast(0)
            for (index in start until old.length()) next.put(old.optString(index))
            next.put(command)
            prefs.edit().putString(QUEUE, next.toString()).apply()
        }

        fun takePending(context: Context): List<String> {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val queue = runCatching { JSONArray(prefs.getString(QUEUE, "[]")) }
                .getOrElse { JSONArray() }
            val values = buildList(queue.length()) {
                for (index in 0 until queue.length()) add(queue.optString(index))
            }
            prefs.edit().remove(QUEUE).apply()
            return values
        }
    }
}
