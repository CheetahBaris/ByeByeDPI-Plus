package io.github.romanvht.byedpi.lab

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.LabActivity
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Постоянное уведомление о ходе AI-подбора.
 *
 * Оно не запускает foreground-сервис: работа идёт в [LabActivity], а уведомление
 * показывает состояние и позволяет остановить подбор, не возвращаясь в приложение.
 *
 * ВАЖНО: `NotificationManager.notify()` — синхронный binder-вызов до
 * system_server. На MIUI он может висеть секундами, и раньше, когда его
 * дёргали с каждого site-прогона с главного потока, это приводило к ANR
 * (система закрывала приложение, ongoing-уведомление оставалось «думает»).
 * Поэтому все post'ы уходят в однопоточный фоновый executor и
 * ограничиваются частотой MIN_INTERVAL_MS: не чаще одного notify в 2 с
 * (кроме финальных состояний — они идут сразу). Последнее состояние
 * гарантированно доставляется (не отбрасывается, а задерживается).
 */
object LabNotifications {

    const val CHANNEL_ID = "ai_lab"
    const val NOTIFICATION_ID = 0x1AB
    const val ACTION_STOP = "io.github.romanvht.byedpi.lab.action.STOP"

    /** Минимальный интервал между notify() для однотипных updates. */
    private const val MIN_INTERVAL_MS = 2_000L

    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "lab-notification").apply { isDaemon = true }
        }

    /** Кэш PendingIntents: создание — тоже binder-вызов, не дёргаем на каждый update. */
    @Volatile private var cachedOpenPending: PendingIntent? = null
    @Volatile private var cachedStopPending: PendingIntent? = null

    @Volatile private var lastNotifyAt = 0L
    @Volatile private var lastKey: String? = null

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.lab_notif_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.lab_notif_channel_desc)
            setShowBadge(false)
            enableVibration(false)
            enableLights(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun update(
        context: Context,
        title: String,
        text: String,
        bigText: String,
        percent: Int?,
        indeterminate: Boolean,
        ongoing: Boolean
    ) {
        val key = "$title|$percent|$ongoing"
        // Финальные состояния («Готово», «Остановлено», «Ошибка») и смена
        // фазы — сразу; однотипный прогресс — с троттлингом, но не теряя
        // последнее значение.
        val fresh = !ongoing || key != lastKey
        val now = SystemClock.uptimeMillis()
        val waitMs = when {
            !ongoing -> 0L
            fresh -> 0L
            else -> (MIN_INTERVAL_MS - (now - lastNotifyAt)).coerceAtLeast(0L)
        }
        val app = context.applicationContext
        scheduler.schedule(
            { post(app, title, text, bigText, percent, indeterminate, ongoing) },
            waitMs,
            TimeUnit.MILLISECONDS
        )
    }

    private fun post(
        context: Context,
        title: String,
        text: String,
        bigText: String,
        percent: Int?,
        indeterminate: Boolean,
        ongoing: Boolean
    ) {
        ensureChannel(context)
        // Ещё раз respect интервала: пока шёл предыдущий notify, могло
        // накопиться несколько обновлений.
        val since = SystemClock.uptimeMillis() - lastNotifyAt
        if (ongoing && since < MIN_INTERVAL_MS) {
            scheduler.schedule(
                { post(context, title, text, bigText, percent, indeterminate, ongoing) },
                MIN_INTERVAL_MS - since,
                TimeUnit.MILLISECONDS
            )
            return
        }
        lastNotifyAt = SystemClock.uptimeMillis()
        lastKey = "$title|$percent|$ongoing"

        val openPending = cachedOpenPending ?: run {
            val pi = PendingIntent.getActivity(
                context,
                41,
                Intent(context, LabActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            cachedOpenPending = pi
            pi
        }
        val stopPending = cachedStopPending ?: run {
            val pi = PendingIntent.getActivity(
                context,
                42,
                Intent(context, LabActivity::class.java).apply {
                    action = ACTION_STOP
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            cachedStopPending = pi
            pi
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setContentIntent(openPending)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setShowWhen(true)

        if (ongoing) {
            builder.addAction(0, context.getString(R.string.lab_notif_stop), stopPending)
        }

        if (percent != null) {
            builder.setProgress(100, percent.coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, indeterminate)
        }

        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.notify(NOTIFICATION_ID, builder.build())
        }
    }

    fun cancel(context: Context) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.cancel(NOTIFICATION_ID)
        }
    }
}
