package com.jarves.mh.runtime

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.jarves.mh.MainActivity
import com.jarves.mh.R
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** How a reminder repeats after it fires. */
internal enum class ReminderRepeat { NONE, DAILY, WEEKLY }

internal data class Reminder(
    val id: String,
    val text: String,
    val triggerAtMillis: Long,
    val repeat: ReminderRepeat,
    val projectId: String,
    val createdAtMillis: Long,
)

/**
 * Reminders live next to agent memory in internal storage
 * (filesDir/agent-memory/reminders.json) and fire as Android notifications
 * through AlarmManager, so they work while the app is closed. Exact alarms
 * are used when Android permits them; otherwise the alarm is inexact and
 * may land a few minutes late, which the tool result says out loud.
 */
internal class ReminderStore(private val file: File) {
    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, "agent-memory/reminders.json"),
    )

    fun list(): List<Reminder> = synchronized(lock) { load() }
        .sortedBy { it.triggerAtMillis }

    fun add(text: String, triggerAtMillis: Long, repeat: ReminderRepeat, projectId: String): Reminder {
        val cleaned = text.trim()
        require(cleaned.isNotEmpty()) { "Reminder text is empty." }
        require(!looksLikeCredential(cleaned)) { "Credentials are never stored in reminders." }
        require(triggerAtMillis > System.currentTimeMillis()) {
            "Reminder time must be in the future."
        }
        val reminder = Reminder(
            id = UUID.randomUUID().toString(),
            text = cleaned.take(MAX_TEXT_CHARS),
            triggerAtMillis = triggerAtMillis,
            repeat = repeat,
            projectId = projectId,
            createdAtMillis = System.currentTimeMillis(),
        )
        synchronized(lock) { save(load() + reminder) }
        return reminder
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val remaining = load().filterNot { it.id == id }
        val removed = remaining.size != load().size
        if (removed) save(remaining)
        removed
    }

    fun replace(reminder: Reminder) = synchronized(lock) {
        save(load().map { if (it.id == reminder.id) reminder else it })
    }

    private fun load(): List<Reminder> {
        if (!file.isFile) return emptyList()
        val raw = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return runCatching { decodeReminders(raw) }.getOrDefault(emptyList())
    }

    private fun save(reminders: List<Reminder>) {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, file.name + ".tmp")
        temporary.writeText(encodeReminders(reminders))
        if (!temporary.renameTo(file)) {
            file.writeText(encodeReminders(reminders))
            temporary.delete()
        }
    }

    companion object {
        private val lock = Any()
        private const val MAX_TEXT_CHARS = 300
    }
}

internal fun encodeReminders(reminders: List<Reminder>): String = JSONArray(
    reminders.map { reminder ->
        JSONObject()
            .put("id", reminder.id)
            .put("text", reminder.text)
            .put("triggerAtMillis", reminder.triggerAtMillis)
            .put("repeat", reminder.repeat.name)
            .put("projectId", reminder.projectId)
            .put("createdAtMillis", reminder.createdAtMillis)
    },
).toString()

internal fun decodeReminders(json: String): List<Reminder> {
    val array = JSONArray(json)
    return buildList {
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            add(
                Reminder(
                    id = item.optString("id"),
                    text = item.optString("text"),
                    triggerAtMillis = item.optLong("triggerAtMillis"),
                    repeat = runCatching {
                        ReminderRepeat.valueOf(item.optString("repeat"))
                    }.getOrDefault(ReminderRepeat.NONE),
                    projectId = item.optString("projectId"),
                    createdAtMillis = item.optLong("createdAtMillis"),
                ),
            )
        }
    }.filter { it.id.isNotBlank() && it.text.isNotBlank() }
}

/** Next trigger for a repeating reminder, always strictly after [nowMillis]. */
internal fun nextTrigger(reminder: Reminder, nowMillis: Long): Long? {
    val step = when (reminder.repeat) {
        ReminderRepeat.NONE -> return null
        ReminderRepeat.DAILY -> 24L * 60 * 60 * 1000
        ReminderRepeat.WEEKLY -> 7L * 24 * 60 * 60 * 1000
    }
    var next = reminder.triggerAtMillis + step
    while (next <= nowMillis) next += step
    return next
}

/**
 * Parses the tool-facing time: an ISO local date-time such as
 * "2027-01-03T07:00" in the phone's timezone, or a relative offset in
 * minutes when [inMinutes] is positive.
 */
internal fun parseReminderTime(at: String, inMinutes: Long, nowMillis: Long): Long {
    if (inMinutes > 0) return nowMillis + inMinutes * 60_000L
    val parsed = runCatching { LocalDateTime.parse(at.trim()) }.getOrNull()
        ?: throw IllegalArgumentException(
            "Use at as ISO local time like 2027-01-03T07:00, or in_minutes.",
        )
    return parsed.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
}

internal fun formatReminderTime(triggerAtMillis: Long): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        .withZone(ZoneId.systemDefault())
        .format(java.time.Instant.ofEpochMilli(triggerAtMillis))

internal object ReminderScheduler {
    const val CHANNEL_ID = "shellverse-reminders"
    const val EXTRA_REMINDER_ID = "reminder_id"

    /** True when Android will fire the alarm at the exact minute. */
    fun schedule(context: Context, reminder: Reminder): Boolean {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        val pending = pendingIntent(context, reminder.id)
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            alarmManager.canScheduleExactAlarms()
        if (exact) {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, reminder.triggerAtMillis, pending,
            )
        } else {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, reminder.triggerAtMillis, pending,
            )
        }
        return exact
    }

    fun cancel(context: Context, reminderId: String) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        alarmManager.cancel(pendingIntent(context, reminderId))
    }

    fun rescheduleAll(context: Context) {
        val store = ReminderStore(context)
        val now = System.currentTimeMillis()
        store.list().forEach { reminder ->
            when {
                reminder.triggerAtMillis > now -> schedule(context, reminder)
                reminder.repeat != ReminderRepeat.NONE -> {
                    nextTrigger(reminder, now)?.let { next ->
                        val moved = reminder.copy(triggerAtMillis = next)
                        store.replace(moved)
                        schedule(context, moved)
                    }
                }
                else -> store.delete(reminder.id)
            }
        }
    }

    private fun pendingIntent(context: Context, reminderId: String): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java)
            .putExtra(EXTRA_REMINDER_ID, reminderId)
        return PendingIntent.getBroadcast(
            context,
            reminderId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** Fires the notification, then reschedules or removes the reminder. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_ID) ?: return
        val store = ReminderStore(context)
        val reminder = store.list().firstOrNull { it.id == id } ?: return
        showNotification(context, reminder)
        val next = nextTrigger(reminder, System.currentTimeMillis())
        if (next != null) {
            val moved = reminder.copy(triggerAtMillis = next)
            store.replace(moved)
            ReminderScheduler.schedule(context, moved)
        } else {
            store.delete(id)
        }
    }

    private fun showNotification(context: Context, reminder: Reminder) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                ReminderScheduler.CHANNEL_ID,
                context.getString(R.string.reminder_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        val openIntent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(ReminderScheduler.EXTRA_REMINDER_ID, reminder.id)
            .putExtra("project_id", reminder.projectId)
        val pending = PendingIntent.getActivity(
            context,
            reminder.id.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, ReminderScheduler.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(context.getString(R.string.reminder_notification_title))
            .setContentText(reminder.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reminder.text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        manager.notify(reminder.id.hashCode(), notification)
    }
}

/** Alarms do not survive a reboot, so re-arm every stored reminder. */
class ReminderBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            ReminderScheduler.rescheduleAll(context)
        }
    }
}
