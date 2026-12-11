package com.agymobile.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.agymobile.MainActivity
import com.agymobile.R
import com.agymobile.model.PendingPermission
import com.agymobile.model.RiskLevel
import com.agymobile.state.AgyIntentExtras

/**
 * Pure-Kotlin notification routing decision for graded permissions (DESIGN_SPEC Section 5).
 * Testable directly on JVM without Android framework dependencies.
 */
data class PermissionNotificationPlan(
    val channelId: String,
    val title: String,
    val body: String,
    val showInlineAllowAction: Boolean,
    val allowOptionId: String?,
    val showInlineRejectAction: Boolean,
    val rejectOptionId: String?,
    val showOpenAppReviewAction: Boolean,
    val lockscreenVisibility: Int,
    val isHighRisk: Boolean
)

object PermissionNotificationPolicy {
    const val CHANNEL_MONITOR = "agy_active_monitor"
    const val CHANNEL_PERM_LOW = "agy_perm_low"
    const val CHANNEL_PERM_HIGH = "agy_perm_high"
    const val CHANNEL_TASK_DONE = "agy_task_done"

    fun plan(
        permission: PendingPermission,
        hideLowRiskOnLockscreen: Boolean
    ): PermissionNotificationPlan {
        val summaryText = buildString {
            if (permission.summary.isNotBlank()) {
                append(permission.summary.trim())
            }
            if (permission.commandOrPath.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append(permission.commandOrPath.trim())
            }
        }.ifBlank { permission.title }

        if (permission.riskLevel == RiskLevel.HIGH) {
            // Security red line (DESIGN_SPEC Section 5.1):
            // HIGH risk NEVER exposes one-tap allow in notifications.
            return PermissionNotificationPlan(
                channelId = CHANNEL_PERM_HIGH,
                title = "高危操作审批：${permission.title}",
                body = summaryText,
                showInlineAllowAction = false,
                allowOptionId = null,
                showInlineRejectAction = false,
                rejectOptionId = null,
                showOpenAppReviewAction = true,
                lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE,
                isHighRisk = true
            )
        }

        val allowOption = permission.findAllowOnceOption()
        val rejectOption = permission.findRejectOption()
        val visibility = if (hideLowRiskOnLockscreen) {
            NotificationCompat.VISIBILITY_PRIVATE
        } else {
            NotificationCompat.VISIBILITY_PUBLIC
        }

        return PermissionNotificationPlan(
            channelId = CHANNEL_PERM_LOW,
            title = "权限审批：${permission.title}",
            body = summaryText,
            showInlineAllowAction = allowOption != null,
            allowOptionId = allowOption?.optionId,
            showInlineRejectAction = rejectOption != null,
            rejectOptionId = rejectOption?.optionId,
            showOpenAppReviewAction = false,
            lockscreenVisibility = visibility,
            isHighRisk = false
        )
    }
}

object NotificationHelper {

    const val MONITOR_NOTIFICATION_ID = 1001

    @Volatile
    private var channelsInitialized = false

    fun ensureChannels(context: Context) {
        if (channelsInitialized) return
        synchronized(this) {
            if (channelsInitialized) return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val monitorChannel = NotificationChannel(
                PermissionNotificationPolicy.CHANNEL_MONITOR,
                context.getString(R.string.channel_monitor_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.channel_monitor_desc)
                setShowBadge(false)
            }

            val lowPermChannel = NotificationChannel(
                PermissionNotificationPolicy.CHANNEL_PERM_LOW,
                context.getString(R.string.channel_perm_low_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.channel_perm_low_desc)
                enableVibration(true)
            }

            val highPermChannel = NotificationChannel(
                PermissionNotificationPolicy.CHANNEL_PERM_HIGH,
                context.getString(R.string.channel_perm_high_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.channel_perm_high_desc)
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }

            val doneChannel = NotificationChannel(
                PermissionNotificationPolicy.CHANNEL_TASK_DONE,
                context.getString(R.string.channel_task_done_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.channel_task_done_desc)
            }

            manager.createNotificationChannels(
                listOf(monitorChannel, lowPermChannel, highPermChannel, doneChannel)
            )
            channelsInitialized = true
        }
    }

    fun buildMonitorNotification(
        context: Context,
        runningCount: Int,
        pendingPermissionCount: Int
    ): Notification {
        ensureChannels(context)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            MONITOR_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = when {
            runningCount > 0 && pendingPermissionCount > 0 ->
                "正在监控 $runningCount 个运行中任务 · $pendingPermissionCount 项待审批"
            pendingPermissionCount > 0 ->
                "有 $pendingPermissionCount 项权限请求等待审批"
            runningCount > 0 ->
                "正在监控 $runningCount 个运行中任务"
            else ->
                "任务已空闲，将在 60 秒后自动释放后台监控"
        }

        return NotificationCompat.Builder(context, PermissionNotificationPolicy.CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle("Tern 远程任务监控")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPendingIntent)
            .build()
    }

    @SuppressLint("MissingPermission")
    fun showPermissionNotification(
        context: Context,
        permission: PendingPermission,
        hideLowRiskOnLockscreen: Boolean
    ) {
        if (!canPostNotifications(context)) return
        ensureChannels(context)

        val plan = PermissionNotificationPolicy.plan(permission, hideLowRiskOnLockscreen)
        val tag = permission.serverId.ifBlank { null }
        val notifId = permissionNotificationId(permission.serverId, permission.reqId)
        val openReviewIntent = createOpenPermissionPendingIntent(context, permission, notifId)

        val publicFallback = NotificationCompat.Builder(context, plan.channelId)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle(if (plan.isHighRisk) "Tern 高危操作待审阅" else "Tern 权限待审批")
            .setContentText("解锁手机以查看详情并审批")
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        val builder = NotificationCompat.Builder(context, plan.channelId)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle(plan.title)
            .setContentText(plan.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(plan.body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(plan.lockscreenVisibility)
            .setPublicVersion(publicFallback)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setContentIntent(openReviewIntent)

        if (plan.showInlineAllowAction && plan.allowOptionId != null) {
            val allowPi = createQuickActionPendingIntent(
                context = context,
                permission = permission,
                optionId = plan.allowOptionId,
                requestCode = notifId * 10 + 1
            )
            builder.addAction(0, "允许一次", allowPi)
        }

        if (plan.showInlineRejectAction && plan.rejectOptionId != null) {
            val rejectPi = createQuickActionPendingIntent(
                context = context,
                permission = permission,
                optionId = plan.rejectOptionId,
                requestCode = notifId * 10 + 2
            )
            builder.addAction(0, "拒绝", rejectPi)
        }

        if (plan.showOpenAppReviewAction) {
            builder.addAction(0, "打开 App 审阅", openReviewIntent)
        }

        NotificationManagerCompat.from(context).notify(tag, notifId, builder.build())
    }

    @SuppressLint("MissingPermission")
    fun showPermissionActionFailedNotification(
        context: Context,
        permission: PendingPermission,
        errorMessage: String
    ) {
        if (!canPostNotifications(context)) return
        ensureChannels(context)
        val tag = permission.serverId.ifBlank { null }
        val notifId = permissionNotificationId(permission.serverId, permission.reqId)
        val openReviewIntent = createOpenPermissionPendingIntent(context, permission, notifId)

        val notification = NotificationCompat.Builder(context, PermissionNotificationPolicy.CHANNEL_PERM_HIGH)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle("快捷审批失败，请打开 App 处理")
            .setContentText("${permission.title}：$errorMessage")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openReviewIntent)
            .addAction(0, "打开 App 审阅", openReviewIntent)
            .build()

        NotificationManagerCompat.from(context).notify(tag, notifId, notification)
    }

    fun cancelPermissionNotification(context: Context, reqId: String, serverId: String? = null) {
        val manager = NotificationManagerCompat.from(context)
        val tag = serverId?.ifBlank { null }
        if (tag != null) {
            manager.cancel(tag, permissionNotificationId(tag, reqId))
        } else {
            manager.cancel(permissionNotificationId(reqId))
        }
    }

    @SuppressLint("MissingPermission")
    fun showTaskCompletedNotification(
        context: Context,
        serverId: String,
        sessionId: String,
        sessionTitle: String,
        failed: Boolean,
        detail: String
    ) {
        if (!canPostNotifications(context)) return
        ensureChannels(context)

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AgyIntentExtras.EXTRA_SERVER_ID, serverId)
            putExtra(AgyIntentExtras.EXTRA_SESSION_ID, sessionId)
        }
        val tag = serverId.ifBlank { null }
        val notifId = taskCompletedNotificationId(serverId, sessionId)
        val pi = PendingIntent.getActivity(
            context,
            notifId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (failed) "任务异常结束：$sessionTitle" else "任务已完成：$sessionTitle"
        val notification = NotificationCompat.Builder(context, PermissionNotificationPolicy.CHANNEL_TASK_DONE)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle(title)
            .setContentText(detail.ifBlank { if (failed) "请打开 App 查看详情" else "Agent 已完成本轮回复" })
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        NotificationManagerCompat.from(context).notify(tag, notifId, notification)
    }

    fun permissionNotificationId(reqId: String): Int =
        20_000 + (reqId.hashCode() and 0x7FFF)

    fun permissionNotificationId(serverId: String, reqId: String): Int =
        if (serverId.isBlank()) permissionNotificationId(reqId)
        else 20_000 + ("$serverId::$reqId".hashCode() and 0x7FFF)

    fun taskCompletedNotificationId(serverId: String, sessionId: String): Int =
        50_000 + ("$serverId::$sessionId".hashCode() and 0x7FFF)

    private fun createOpenPermissionPendingIntent(
        context: Context,
        permission: PendingPermission,
        requestCode: Int
    ): PendingIntent {
        val deepLinkUri = Uri.Builder()
            .scheme("agymobile")
            .authority("permission")
            .appendPath(permission.reqId)
            .appendQueryParameter("server_id", permission.serverId)
            .appendQueryParameter("session_id", permission.sessionId)
            .build()
        val intent = Intent(Intent.ACTION_VIEW, deepLinkUri, context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AgyIntentExtras.EXTRA_PERMISSION_REQ_ID, permission.reqId)
            putExtra(AgyIntentExtras.EXTRA_SERVER_ID, permission.serverId)
            putExtra(AgyIntentExtras.EXTRA_SESSION_ID, permission.sessionId)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createQuickActionPendingIntent(
        context: Context,
        permission: PendingPermission,
        optionId: String,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(context, PermissionActionReceiver::class.java).apply {
            action = PermissionActionReceiver.ACTION_RESPOND_PERMISSION
            putExtra(PermissionActionReceiver.EXTRA_SERVER_ID, permission.serverId)
            putExtra(PermissionActionReceiver.EXTRA_SESSION_ID, permission.sessionId)
            putExtra(PermissionActionReceiver.EXTRA_REQ_ID, permission.reqId)
            putExtra(PermissionActionReceiver.EXTRA_OPTION_ID, optionId)
            putExtra(PermissionActionReceiver.EXTRA_RISK_LEVEL, permission.riskLevel.wireValue)
            putExtra(PermissionActionReceiver.EXTRA_TITLE, permission.title)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }
}
