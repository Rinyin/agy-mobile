package com.agymobile.service

import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.agymobile.AgyMobileApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Pure-Kotlin 60-second grace timer controller so service lifecycle behavior is JVM unit-testable.
 */
class IdleGraceStopController(
    private val scope: CoroutineScope,
    private val gracePeriodMs: Long = DEFAULT_GRACE_PERIOD_MS,
    private val onGraceElapsed: () -> Unit
) {
    private var timerJob: Job? = null

    fun onActiveTaskCountsChanged(runningCount: Int, pendingPermissionCount: Int) {
        val hasActive = runningCount > 0 || pendingPermissionCount > 0
        if (hasActive) {
            cancelTimer()
        } else if (timerJob == null || timerJob?.isActive != true) {
            timerJob = scope.launch {
                delay(gracePeriodMs)
                onGraceElapsed()
            }
        }
    }

    fun cancelTimer() {
        timerJob?.cancel()
        timerJob = null
    }

    fun isGraceCountdownActive(): Boolean = timerJob?.isActive == true

    companion object {
        const val DEFAULT_GRACE_PERIOD_MS = 60_000L
    }
}

/**
 * Foreground service (`remoteMessaging`, Android 14/15 compliant — never `dataSync`)
 * keeping Bridge WebSocket streams alive while any connected server has running sessions
 * or pending permission approvals.
 * Automatically calls `stopSelf()` after a 60-second grace period once all sessions
 * return to `idle` and pending permissions are empty (DESIGN_SPEC Section 7.3).
 */
class ActiveTaskMonitorService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var monitorJob: Job? = null
    private var latestStartId: Int = 0
    private lateinit var graceController: IdleGraceStopController

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannels(this)
        graceController = IdleGraceStopController(
            scope = serviceScope,
            gracePeriodMs = IdleGraceStopController.DEFAULT_GRACE_PERIOD_MS,
            onGraceElapsed = {
                val repo = (application as? AgyMobileApplication)?.container?.repository
                if (repo != null && (repo.globalRunningCount.value > 0 || repo.allPendingPermissions.value.isNotEmpty())) {
                    return@IdleGraceStopController
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(latestStartId)
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val initialRunning = intent?.getIntExtra(EXTRA_RUNNING_COUNT, 0) ?: 0
        val initialPending = intent?.getIntExtra(EXTRA_PENDING_COUNT, 0) ?: 0

        val notification = NotificationHelper.buildMonitorNotification(
            context = this,
            runningCount = initialRunning,
            pendingPermissionCount = initialPending
        )
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(
                this,
                NotificationHelper.MONITOR_NOTIFICATION_ID,
                notification,
                serviceType
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "Unable to enter foreground monitor mode: ${e.message}")
            stopSelf(startId)
            return START_NOT_STICKY
        } catch (e: IllegalStateException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "Foreground monitor start disallowed by system: ${e.message}")
                stopSelf(startId)
                return START_NOT_STICKY
            }
            throw e
        }

        startObservingRepository()
        return START_STICKY
    }

    private fun startObservingRepository() {
        if (monitorJob?.isActive == true) return
        val app = application as? AgyMobileApplication ?: return
        val repository = app.container.repository

        monitorJob = serviceScope.launch {
            combine(
                repository.globalRunningCount,
                repository.allPendingPermissions
            ) { runningCount, pendingPermissions ->
                runningCount to pendingPermissions.size
            }.collect { (runningCount, pendingCount) ->
                updateMonitorNotification(runningCount, pendingCount)
                graceController.onActiveTaskCountsChanged(runningCount, pendingCount)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun updateMonitorNotification(runningCount: Int, pendingCount: Int) {
        if (!NotificationHelper.canPostNotifications(this)) return
        val updated = NotificationHelper.buildMonitorNotification(
            context = this,
            runningCount = runningCount,
            pendingPermissionCount = pendingCount
        )
        NotificationManagerCompat.from(this)
            .notify(NotificationHelper.MONITOR_NOTIFICATION_ID, updated)
    }

    override fun onDestroy() {
        graceController.cancelTimer()
        monitorJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "ActiveTaskMonitorSvc"
        private const val EXTRA_RUNNING_COUNT = "extra_running_count"
        private const val EXTRA_PENDING_COUNT = "extra_pending_count"

        fun startOrUpdate(context: Context, runningCount: Int, pendingPermissionCount: Int) {
            if (runningCount <= 0 && pendingPermissionCount <= 0) return
            val intent = Intent(context, ActiveTaskMonitorService::class.java).apply {
                putExtra(EXTRA_RUNNING_COUNT, runningCount)
                putExtra(EXTRA_PENDING_COUNT, pendingPermissionCount)
            }
            runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }
    }
}
