package io.github.myungjoo.atether.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.myungjoo.atether.R
import io.github.myungjoo.atether.relay.PairingRequest
import io.github.myungjoo.atether.ui.MainActivity

object Notifications {
    const val STATUS_ID = 1
    private const val PAIRING_ID = 2
    private const val ALERT_ID = 3
    private const val WIFI_STOPPED_ID = 4
    private const val CH_STATUS = "status"
    private const val CH_PAIRING = "pairing"
    private const val CH_ALERTS = "alerts"

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CH_STATUS, context.getString(R.string.channel_status), NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(CH_PAIRING, context.getString(R.string.channel_pairing), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(CH_ALERTS, context.getString(R.string.channel_alerts), NotificationManager.IMPORTANCE_DEFAULT),
            ),
        )
    }

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    /** Actions for the running service; they do not start sharing, so no foreground start. */
    private fun serviceAction(context: Context, requestCode: Int, action: String, approve: Boolean = false): PendingIntent =
        PendingIntent.getService(
            context, requestCode,
            Intent(context, RelayService::class.java).setAction(action).putExtra(RelayService.EXTRA_APPROVE, approve),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    fun status(context: Context, title: String, text: String): Notification =
        Notification.Builder(context, CH_STATUS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(context))
            .addAction(
                Notification.Action.Builder(null, context.getString(R.string.notif_stop), serviceAction(context, 10, RelayService.ACTION_STOP)).build(),
            )
            .build()

    fun showPairing(context: Context, request: PairingRequest) {
        val n = Notification.Builder(context, CH_PAIRING)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.notif_pair_title))
            .setContentText(context.getString(R.string.notif_pair_text, request.name, request.code))
            .setContentIntent(openApp(context))
            .setAutoCancel(true)
            .addAction(
                Notification.Action.Builder(null, context.getString(R.string.pair_allow), serviceAction(context, 11, RelayService.ACTION_PAIR_DECISION, true)).build(),
            )
            .addAction(
                Notification.Action.Builder(null, context.getString(R.string.pair_deny), serviceAction(context, 12, RelayService.ACTION_PAIR_DECISION, false)).build(),
            )
            .build()
        notify(context, PAIRING_ID, n)
    }

    fun cancelPairing(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(PAIRING_ID)

    /** Silent: the user was not using it. */
    fun wifiStopped(context: Context, minutes: Int) = post(
        context, WIFI_STOPPED_ID, CH_STATUS, context.getString(R.string.notif_wifi_stopped_title),
        context.getString(R.string.notif_wifi_stopped_text, minutes),
    )

    fun alert(context: Context, title: String, text: String) = post(context, ALERT_ID, CH_ALERTS, title, text)

    private fun post(context: Context, id: Int, channel: String, title: String, text: String) {
        val n = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp(context))
            .setAutoCancel(true)
            .build()
        notify(context, id, n)
    }

    fun enabled(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    /** Returns false when the user has not allowed notifications. */
    fun notify(context: Context, id: Int, n: Notification): Boolean {
        if (!enabled(context)) return false
        context.getSystemService(NotificationManager::class.java).notify(id, n)
        return true
    }
}
