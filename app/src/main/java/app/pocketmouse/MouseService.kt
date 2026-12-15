package app.pocketmouse

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps the Bluetooth mouse alive while the screen is off or you're in another app,
 * with a notification for play/pause, disconnect and turning PocketMouse off.
 */
@SuppressLint("MissingPermission")
class MouseService : Service(), HidMouse.Listener {

    private lateinit var hid: HidMouse

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "PocketMouse connection", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows while your phone is acting as a mouse"
                setShowBadge(false)
            }
        )
        hid = HidMouse.get(this)
        goForeground(hid.state, hid.stateDevice)
        hid.addListener(this)
        hid.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> hid.media(HidMouse.MEDIA_PLAY)
            ACTION_DISCONNECT -> hid.disconnect()
            ACTION_OFF -> {
                hid.removeListener(this)
                hid.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendBroadcast(Intent(ACTION_OFF).setPackage(packageName))
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        hid.removeListener(this)
        super.onDestroy()
    }

    override fun onHidState(state: HidMouse.State, device: BluetoothDevice?) {
        if (!hid.stopped) goForeground(state, device)
    }

    private fun goForeground(state: HidMouse.State, device: BluetoothDevice?) {
        val n = build(state, device)
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(ID, n)
        } catch (e: Exception) {
            // Missing Bluetooth permission (Android 14 checks it here): run without the service.
            stopSelf()
        }
    }

    private fun build(state: HidMouse.State, device: BluetoothDevice?): Notification {
        val name = device?.let { d -> try { d.name } catch (_: SecurityException) { null } } ?: "computer"
        val text = when (state) {
            HidMouse.State.CONNECTED -> "Connected to $name"
            HidMouse.State.CONNECTING -> "Connecting to $name…"
            HidMouse.State.READY -> "Waiting for your computer"
            HidMouse.State.STARTING -> "Starting Bluetooth…"
            HidMouse.State.UNSUPPORTED -> "Bluetooth mouse not supported on this phone"
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        fun action(a: String, req: Int) = PendingIntent.getService(
            this, req, Intent(this, MouseService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("PocketMouse")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (state == HidMouse.State.CONNECTED) {
            b.addAction(Notification.Action.Builder(null, "Play/Pause", action(ACTION_PLAY, 1)).build())
            b.addAction(Notification.Action.Builder(null, "Disconnect", action(ACTION_DISCONNECT, 2)).build())
        }
        b.addAction(Notification.Action.Builder(null, "Turn off", action(ACTION_OFF, 3)).build())
        return b.build()
    }

    companion object {
        private const val CHANNEL = "connection"
        private const val ID = 1
        const val ACTION_PLAY = "app.pocketmouse.PLAY"
        const val ACTION_DISCONNECT = "app.pocketmouse.DISCONNECT"
        const val ACTION_OFF = "app.pocketmouse.OFF"

        fun start(context: Context) {
            try { context.startForegroundService(Intent(context, MouseService::class.java)) } catch (_: Exception) {
                HidMouse.get(context).start()   // e.g. background start not allowed: run without the service
            }
        }
    }
}
