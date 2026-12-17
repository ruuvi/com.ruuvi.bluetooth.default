package com.ruuvi.station.bluetooth

import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.NotificationManager.IMPORTANCE_LOW
import android.app.Service
import android.content.Context
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.ruuvi.station.bluetooth.util.ScannerSettings
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.android.closestDI
import org.kodein.di.instance
import timber.log.Timber
import java.util.*
import kotlin.concurrent.schedule
import kotlin.math.abs

class BluetoothForegroundService : Service(), DIAware {
    override val di: DI by closestDI()
    private val scannerSettings: ScannerSettings by instance()
    val bluetoothInteractor: BluetoothInteractor by instance()
    private val handler = Handler(Looper.getMainLooper())

    private var scanner = object : Runnable {
        var lastWidgetUpdate = 0L
        override fun run() {
            Timber.d("Start scanning in foreground service")
            bluetoothInteractor.startScan(true)
            Timer(false).schedule(bluetoothInteractor.getWorkTime()) {
                bluetoothInteractor.stopScanningFromBackground()
            }
            if (abs(Date().time - lastWidgetUpdate) > WIDGET_UPDATE_INTERVAL) {
                scannerSettings.getSimpleWidgetUpdatePendingIntent()?.send()
                scannerSettings.getComplexWidgetUpdatePendingIntent()?.send()
                lastWidgetUpdate = Date().time
            }
            val interval = scannerSettings.getBackgroundScanIntervalMilliseconds()
            Timber.d("Scheduling scanning with interval = $interval")
            handler.postDelayed(this, interval)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Timber.d("Starting foreground service for bluetooth scan")
        createNotificationChannel()

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationCompat.Builder(this, CHANNEL_ID)
        } else {
            NotificationCompat.Builder(this)
        }
        with(builder) {
            setSmallIcon(scannerSettings.getNotificationIconId())
            setContentTitle(scannerSettings.getNotificationTitle())
            setStyle(NotificationCompat.BigTextStyle().bigText(scannerSettings.getNotificationText()))
            setNumber(0)
            setShowWhen(false)
            scannerSettings.getNotificationPendingIntent()?.let { pendingIntent ->
                setContentIntent(pendingIntent)
            }
        }

        val interval = scannerSettings.getBackgroundScanIntervalMilliseconds()
        Timber.d("Scheduling scanning with interval = $interval")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(ID, builder.build(), FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(ID, builder.build())
        }

        // Only after startForeground(): from here on a stop() may call stopService() safely.
        val stopNow = synchronized(lock) {
            pendingStarts = (pendingStarts - 1).coerceAtLeast(0)
            stopRequested
        }
        if (stopNow) {
            // stopSelfResult only stops when no newer start is waiting; that start comes
            // back here and stops the service then.
            Timber.d("Stop was requested before the service started")
            handler.removeCallbacks(scanner)
            if (stopSelfResult(startId)) {
                synchronized(lock) {
                    // A start made meanwhile keeps its own stop request.
                    if (pendingStarts == 0) stopRequested = false
                }
            }
            return START_NOT_STICKY
        }

        handler.removeCallbacks(scanner)
        handler.postDelayed(scanner, interval)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onDestroy() {
        Timber.d("Destroy of foreground service for bluetooth scan")
        handler.removeCallbacks(scanner)
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Timber.d("Creating NotificationChannel ID = $CHANNEL_ID; NAME = $CHANNEL_NAME ")
            val serviceChannel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    IMPORTANCE_LOW
            )
                    .apply {
                        setShowBadge(false)
                    }

            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(serviceChannel)
        }
    }

    companion object {
        const val ID = 1337
        const val CHANNEL_ID = "foreground_scanner_channel"
        const val CHANNEL_NAME = "RuuviStation foreground scanner"
        const val WIDGET_UPDATE_INTERVAL = 5 * 60 * 1000

        // Starts that have not reached startForeground() yet. Stopping the service in that window
        // makes Android crash the app (ForegroundServiceDidNotStartInTimeException). Both fields
        // are only read and changed under the lock, so start, stop and onStartCommand can run on
        // different threads.
        private val lock = Any()
        private var pendingStarts = 0
        private var stopRequested = false

        fun start(context: Context) {
            val serviceIntent = Intent(context, BluetoothForegroundService::class.java)
            Timber.d("starting FS from companion")
            synchronized(lock) {
                stopRequested = false
                pendingStarts++
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
            } catch (e: RuntimeException) {
                synchronized(lock) { pendingStarts = (pendingStarts - 1).coerceAtLeast(0) }
                throw e
            }
        }

        fun stop(context: Context) {
            // stopService() is called under the lock, so a start on another thread cannot
            // slip in between the check and the stop. It does not call back into the app.
            synchronized(lock) {
                stopRequested = pendingStarts > 0
                if (stopRequested) {
                    Timber.d("FS start is pending, stopping it once it has started")
                    return
                }
                context.stopService(Intent(context, BluetoothForegroundService::class.java))
            }
        }
    }
}