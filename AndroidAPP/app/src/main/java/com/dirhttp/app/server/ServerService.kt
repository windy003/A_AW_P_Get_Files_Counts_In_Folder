package com.dirhttp.app.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.dirhttp.app.MainActivity
import com.dirhttp.app.R
import com.dirhttp.app.util.NetworkUtils
import com.dirhttp.app.widget.DirWidgetProvider

/**
 * Keeps the local HTTP server alive while the app is in the background. It always runs as a
 * foreground service so Android does not silently suspend the listening socket.
 */
class ServerService : Service() {

    private var server: LocalHttpServer? = null
    private val prefs by lazy {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val widgetRefreshHandler = Handler(Looper.getMainLooper())
    private var widgetRefreshLoopStarted = false
    private val widgetRefreshTicker = object : Runnable {
        override fun run() {
            if (!widgetRefreshLoopStarted) return
            try {
                DirWidgetProvider.requestRefreshAll(this@ServerService)
            } catch (e: Exception) {
                Log.w(TAG, "Could not refresh widgets", e)
            }
            widgetRefreshHandler.postDelayed(this, WIDGET_REFRESH_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopWidgetRefreshLoop()
            stopServer()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (server != null) {
            ServerStateHolder.current.let { state ->
                if (state.status == ServerState.Status.RUNNING) {
                    postNotification(state)
                    broadcastState(state)
                    startWidgetRefreshLoop()
                }
            }
            return START_STICKY
        }

        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(getString(R.string.notification_starting)),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not enter foreground mode", e)
            publishState(
                ServerState(
                    status = ServerState.Status.ERROR,
                    error = "无法启动前台服务：${e.message.orEmpty()}"
                )
            )
            stopSelf()
            return START_NOT_STICKY
        }

        publishState(ServerState(status = ServerState.Status.STARTING))

        return try {
            val localServer = LocalHttpServer(applicationContext)
            val port = localServer.start()
            server = localServer
            val baseUrl = NetworkUtils.baseUrl(port)
            val state = ServerState(
                status = ServerState.Status.RUNNING,
                port = port,
                baseUrl = baseUrl
            )
            prefs.edit()
                .putInt(KEY_LAST_PORT, port)
                .putString(KEY_LAST_BASE_URL, baseUrl)
                .apply()
            publishState(state)
            postNotification(state)
            startWidgetRefreshLoop()
            START_STICKY
        } catch (e: Exception) {
            Log.e(TAG, "Could not start HTTP server", e)
            publishState(
                ServerState(
                    status = ServerState.Status.ERROR,
                    error = e.message ?: "HTTP 服务启动失败"
                )
            )
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        stopWidgetRefreshLoop()
        stopServer(publishStopped = false)
        if (ServerStateHolder.current.status != ServerState.Status.ERROR) {
            publishState(ServerState(status = ServerState.Status.STOPPED))
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startWidgetRefreshLoop() {
        if (widgetRefreshLoopStarted) return
        widgetRefreshLoopStarted = true
        widgetRefreshHandler.post(widgetRefreshTicker)
    }

    private fun stopWidgetRefreshLoop() {
        widgetRefreshLoopStarted = false
        widgetRefreshHandler.removeCallbacks(widgetRefreshTicker)
    }

    private fun stopServer(publishStopped: Boolean = true) {
        server?.stop()
        server = null
        if (publishStopped) {
            publishState(ServerState(status = ServerState.Status.STOPPED))
        }
    }

    private fun publishState(state: ServerState) {
        ServerStateHolder.current = state
        broadcastState(state)
    }

    private fun broadcastState(state: ServerState) {
        val intent = Intent(ACTION_STATE_CHANGED).setPackage(packageName)
        intent.putExtra(EXTRA_STATUS, state.status.name)
        sendBroadcast(intent)
    }

    private fun postNotification(state: ServerState) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotificationForState(state))
    }

    private fun buildNotificationForState(state: ServerState): Notification {
        val text = when (state.status) {
            ServerState.Status.RUNNING -> {
                getString(R.string.notification_running_text, state.baseUrl.orEmpty())
            }
            ServerState.Status.STARTING -> getString(R.string.notification_starting)
            ServerState.Status.ERROR -> state.error ?: getString(R.string.notification_error)
            ServerState.Status.STOPPED -> getString(R.string.notification_stopped)
        }
        return buildNotification(text)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_server)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.stop_service), stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val TAG = "ServerService"
        private const val CHANNEL_ID = "dirhttp_server"
        private const val NOTIFICATION_ID = 1001
        private const val WIDGET_REFRESH_INTERVAL_MS = 60_000L
        private const val PREFS_NAME = "server_state"
        private const val KEY_LAST_PORT = "last_port"
        private const val KEY_LAST_BASE_URL = "last_base_url"
        private const val ACTION_START = "com.dirhttp.app.action.START_SERVER"
        private const val ACTION_STOP = "com.dirhttp.app.action.STOP_SERVER"
        const val ACTION_STATE_CHANGED = "com.dirhttp.app.action.SERVER_STATE_CHANGED"
        const val EXTRA_STATUS = "status"

        fun start(context: Context): Boolean {
            return try {
                val intent = Intent(context, ServerService::class.java)
                    .setAction(ACTION_START)
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: Exception) {
                Log.e(TAG, "Could not start service", e)
                ServerStateHolder.current = ServerState(
                    status = ServerState.Status.ERROR,
                    error = e.message ?: "无法启动服务"
                )
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ServerService::class.java))
        }

        fun lastPort(context: Context): Int =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_LAST_PORT, LocalHttpServer.DEFAULT_PORT)

        fun lastBaseUrl(context: Context): String {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(KEY_LAST_BASE_URL, null)
                ?: NetworkUtils.localBaseUrl(lastPort(context))
        }

        fun localApiUrl(context: Context): String =
            "${NetworkUtils.localBaseUrl(lastPort(context))}/api/roots"
    }
}
