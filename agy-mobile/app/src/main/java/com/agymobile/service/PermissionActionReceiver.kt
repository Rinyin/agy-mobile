package com.agymobile.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.agymobile.AgyMobileApplication
import com.agymobile.model.BridgeApiException
import com.agymobile.model.PendingPermission
import com.agymobile.model.RiskLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap

/**
 * Handles inline "允许一次" / "拒绝" quick-approval actions from LOW-risk notifications.
 * Executes REST call asynchronously via `goAsync()` with explicit timeout and
 * enforces defense-in-depth refusal for non-LOW risk intents.
 */
class PermissionActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RESPOND_PERMISSION) return

        val serverId = intent.getStringExtra(EXTRA_SERVER_ID).orEmpty()
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        val reqId = intent.getStringExtra(EXTRA_REQ_ID).orEmpty()
        val optionId = intent.getStringExtra(EXTRA_OPTION_ID).orEmpty()
        val riskLevel = RiskLevel.fromWire(intent.getStringExtra(EXTRA_RISK_LEVEL))
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "权限审批" }

        if (serverId.isBlank() || reqId.isBlank() || optionId.isBlank()) return

        // Defense-in-depth: never execute quick inline approval for HIGH risk
        if (riskLevel != RiskLevel.LOW) return

        val app = context.applicationContext as? AgyMobileApplication ?: return
        val dedupKey = "$serverId::$reqId"
        if (!inFlightKeys.add(dedupKey)) return
        val pendingResult = goAsync()

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val result = withTimeout(ACTION_TIMEOUT_MS) {
                    app.container.repository.respondPermission(
                        serverId = serverId,
                        reqId = reqId,
                        optionId = optionId,
                        source = "notification"
                    )
                }
                val error = result.exceptionOrNull()
                if (result.isSuccess || isStalePermissionError(error)) {
                    NotificationHelper.cancelPermissionNotification(context, reqId, serverId = serverId)
                } else {
                    val err = error?.message ?: "网络请求失败"
                    NotificationHelper.showPermissionActionFailedNotification(
                        context = context,
                        permission = PendingPermission(
                            reqId = reqId,
                            sessionId = sessionId,
                            serverId = serverId,
                            toolName = "",
                            title = title,
                            summary = "",
                            commandOrPath = "",
                            diffPreview = null,
                            riskLevel = RiskLevel.LOW,
                            options = emptyList()
                        ),
                        errorMessage = err
                    )
                }
            } catch (e: Exception) {
                if (isStalePermissionError(e)) {
                    NotificationHelper.cancelPermissionNotification(context, reqId, serverId = serverId)
                } else {
                    NotificationHelper.showPermissionActionFailedNotification(
                        context = context,
                        permission = PendingPermission(
                            reqId = reqId,
                            sessionId = sessionId,
                            serverId = serverId,
                            toolName = "",
                            title = title,
                            summary = "",
                            commandOrPath = "",
                            diffPreview = null,
                            riskLevel = RiskLevel.LOW,
                            options = emptyList()
                        ),
                        errorMessage = e.message ?: "请求超时"
                    )
                }
            } finally {
                inFlightKeys.remove(dedupKey)
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_RESPOND_PERMISSION = "com.agymobile.action.RESPOND_PERMISSION"
        const val EXTRA_SERVER_ID = "extra_server_id"
        const val EXTRA_SESSION_ID = "extra_session_id"
        const val EXTRA_REQ_ID = "extra_req_id"
        const val EXTRA_OPTION_ID = "extra_option_id"
        const val EXTRA_RISK_LEVEL = "extra_risk_level"
        const val EXTRA_TITLE = "extra_title"
        // Keep safely under Android's ~10s BroadcastReceiver.goAsync() ANR window.
        internal const val ACTION_TIMEOUT_MS = 8_000L
        private val inFlightKeys = ConcurrentHashMap.newKeySet<String>()

        internal fun isStalePermissionError(error: Throwable?): Boolean =
            error is BridgeApiException && error.httpStatus == 404
    }
}
