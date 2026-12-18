package de.worktime

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import de.worktime.data.WorkSessionStore
import de.worktime.data.adjustedWeeklyTargetMinutes
import de.worktime.data.totalNetMinutes
import de.worktime.domain.WorkTimeCalculator
import de.worktime.ui.MainActivity
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class TargetNotificationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                deliverIfEligible(context)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun deliverIfEligible(context: Context) {
        val store = WorkSessionStore(context)
        val session = store.session.first()
        val settings = store.settings.first()
        val entries = store.weekEntries.first()
        val today = LocalDate.now()
        if (!session.isRunning || session.startTimeMillis <= 0 || !settings.notificationsEnabled) {
            cancelTargetNotification(context)
            return
        }

        val grossMinutes = (
            (System.currentTimeMillis() - session.startTimeMillis).coerceAtLeast(0) / 60_000
        ).toInt()
        val dailyThreshold =
            (settings.dailyTargetMinutes - settings.notificationOffsetMinutes).coerceAtLeast(0)
        val netMinutes = WorkTimeCalculator.calculateNetMinutes(grossMinutes, settings.breakConfig)
        val completedWeekMinutes = entries.totalNetMinutes(
            settings.breakConfig,
            excluding = today.dayOfWeek
        )
        val weeklyTargetMinutes = entries.adjustedWeeklyTargetMinutes(
            weeklyTargetMinutes = settings.weeklyTargetMinutes,
            workDaysPerWeek = settings.workDaysPerWeek,
            excluding = today.dayOfWeek
        )
        val dailyReached = settings.lastNotificationDate != today.toString() &&
            netMinutes >= dailyThreshold
        val weeklyReached =
            settings.lastWeeklyNotification != WorkSessionStore.weekId(today) &&
                completedWeekMinutes + netMinutes >= weeklyTargetMinutes
        // Reale Minuten bis zum Tagesziel inkl. Pausen; 0, wenn es schon erreicht ist.
        val remainingMinutes = (
            WorkTimeCalculator.grossMinutesToReachNetTarget(
                settings.dailyTargetMinutes,
                settings.breakConfig
            ) - grossMinutes
            ).coerceAtLeast(0)
        val earlyDaily = !weeklyReached && remainingMinutes > 0
        if (!dailyReached && !weeklyReached) {
            scheduleTargetNotification(
                context,
                session.startTimeMillis,
                settings,
                completedWeekMinutes,
                weeklyTargetMinutes = weeklyTargetMinutes
            )
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            // Alarm already consumed — retry later instead of dropping the reminder.
            scheduleTargetNotification(
                context,
                session.startTimeMillis,
                settings,
                completedWeekMinutes,
                notBeforeMillis = System.currentTimeMillis() + TARGET_NOTIFICATION_RETRY_DELAY_MS,
                weeklyTargetMinutes = weeklyTargetMinutes
            )
            return
        }

        createNotificationChannel(context)
        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(
                context.getString(
                    when {
                        weeklyReached -> R.string.weekly_target_notification_title
                        earlyDaily -> R.string.target_notification_title_early
                        else -> R.string.target_notification_title
                    }
                )
            )
            .setContentText(
                when {
                    weeklyReached -> context.getString(
                        R.string.weekly_target_notification_text,
                        WorkTimeCalculator.formatDuration(weeklyTargetMinutes)
                    )
                    earlyDaily -> context.getString(
                        R.string.target_notification_text_early,
                        remainingMinutes
                    )
                    else -> context.getString(R.string.target_notification_text)
                }
            )
            .setContentIntent(openAppIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(TARGET_NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            scheduleTargetNotification(
                context,
                session.startTimeMillis,
                settings,
                completedWeekMinutes,
                notBeforeMillis = System.currentTimeMillis() + TARGET_NOTIFICATION_RETRY_DELAY_MS,
                weeklyTargetMinutes = weeklyTargetMinutes
            )
            return
        }
        if (weeklyReached) store.markWeeklyNotificationShown(today)
        if (dailyReached) store.markNotificationShown(today)
        scheduleTargetNotification(
            context,
            session.startTimeMillis,
            store.settings.first(),
            completedWeekMinutes,
            weeklyTargetMinutes = weeklyTargetMinutes
        )
    }

    private fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.target_notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }

    companion object {
        private const val CHANNEL_ID = "daily_target"
    }
}