package com.lumen.app.worker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.SystemClock
import androidx.annotation.DrawableRes
import com.lumen.app.MainActivity
import com.lumen.app.R
import com.lumen.app.di.ApplicationScope
import com.lumen.app.domain.usecase.IndexLibraryUseCase
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val CHANNEL_ID = "lumen_indexing"

/** Its own id: the progress notification goes when the worker ends. */
internal const val PAUSED_NOTIFICATION_ID = 1002

internal enum class ReadingButton(@param:DrawableRes val icon: Int, val label: String) {
    PAUSE(R.drawable.ic_notification_pause, "Pause"),
    STOP(R.drawable.ic_notification_stop, "Stop"),
    RESUME(R.drawable.ic_notification_resume, "Resume"),
}

/**
 * The buttons are symbols only. Since Android 7 an ordinary notification button shows just its
 * text; MediaStyle shows the symbol, reads the label to TalkBack and, without a media session,
 * stays an ordinary notification.
 */
// @spec LIB-IDX-025
internal fun readingNotification(
    context: Context,
    title: String,
    text: String,
    vararg buttons: ReadingButton,
): Notification {
    context.getSystemService(NotificationManager::class.java).createNotificationChannel(
        NotificationChannel(CHANNEL_ID, "PDF Indexing", NotificationManager.IMPORTANCE_LOW)
            .apply { description = "Shows progress while Lumen indexes your PDFs" }
    )
    val builder = Notification.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        // The launcher's own intent: any other would put a second Lumen over an open picker.
        // @spec LIB-IDX-020
        .setContentIntent(
            PendingIntent.getActivity(
                context, 0,
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClass(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        )
        .setContentTitle(title)
        .setContentText(text)
        .setOnlyAlertOnce(true)
        .setOngoing(ReadingButton.RESUME !in buttons)
        // MediaStyle would say that something is playing.
        .setCategory(Notification.CATEGORY_PROGRESS)
        .setStyle(Notification.MediaStyle().setShowActionsInCompactView(*buttons.indices.toList().toIntArray()))
    for (button in buttons) {
        val tap = Intent(context, ReadingControlReceiver::class.java).setAction(button.name)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        builder.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(context, button.icon), button.label,
                PendingIntent.getBroadcast(context, 0, tap, PendingIntent.FLAG_IMMUTABLE),
            ).build()
        )
    }
    return builder.build()
}

/** The buttons of the notification. */
// @spec LIB-IDX-026, LIB-IDX-027
@AndroidEntryPoint
class ReadingControlReceiver : BroadcastReceiver() {
    @Inject lateinit var indexLibrary: IndexLibraryUseCase
    @Inject @ApplicationScope lateinit var appScope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent) {
        val button = ReadingButton.entries.firstOrNull { it.name == intent.action } ?: return
        // The tap allows a foreground service for 30 seconds, although Lumen is in the background.
        if (button == ReadingButton.RESUME) IndexWorker.foregroundAllowedUntil = SystemClock.elapsedRealtime() + 20_000
        val pending = goAsync()
        appScope.launch {
            try {
                when (button) {
                    ReadingButton.PAUSE -> {
                        indexLibrary.pause()
                        context.getSystemService(NotificationManager::class.java).notify(
                            PAUSED_NOTIFICATION_ID,
                            readingNotification(
                                context, "Reading is paused", "Lumen reads no PDFs until you resume.", ReadingButton.RESUME,
                            ),
                        )
                    }
                    ReadingButton.STOP -> indexLibrary.stop()
                    ReadingButton.RESUME -> indexLibrary.resume()
                }
            } finally {
                pending.finish()
            }
        }
    }
}
