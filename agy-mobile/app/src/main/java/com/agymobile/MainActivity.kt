package com.agymobile

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.agymobile.state.AgyIntentExtras
import com.agymobile.state.AgyMainViewModel
import com.agymobile.ui.screens.AgyMobileApp

class MainActivity : ComponentActivity() {

    private val viewModel: AgyMainViewModel by viewModels {
        val app = application as AgyMobileApplication
        AgyMainViewModel.provideFactory(app.container.repository)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)
        setContent {
            AgyMobileApp(viewModel = viewModel)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return

        val extraReqId = intent.getStringExtra(AgyIntentExtras.EXTRA_PERMISSION_REQ_ID)
        if (!extraReqId.isNullOrBlank()) {
            val serverId = intent.getStringExtra(AgyIntentExtras.EXTRA_SERVER_ID)
            val sessionId = intent.getStringExtra(AgyIntentExtras.EXTRA_SESSION_ID)
            viewModel.openPermissionById(
                reqId = extraReqId,
                serverId = serverId,
                sessionId = sessionId
            )
            return
        }

        val extraSessionId = intent.getStringExtra(AgyIntentExtras.EXTRA_SESSION_ID)
        if (!extraSessionId.isNullOrBlank()) {
            val serverId = intent.getStringExtra(AgyIntentExtras.EXTRA_SERVER_ID)
            viewModel.openSession(serverId = serverId, sessionId = extraSessionId)
            return
        }

        val data = intent.data ?: return
        when (data.scheme?.lowercase()) {
            "agybridge" -> {
                viewModel.pairFromUri(data.toString())
            }
            "agymobile" -> {
                if (data.host.equals("permission", ignoreCase = true)) {
                    val reqId = data.lastPathSegment
                    val serverId = data.getQueryParameter("server_id")
                    val sessionId = data.getQueryParameter("session_id")
                    if (!reqId.isNullOrBlank()) {
                        viewModel.openPermissionById(
                            reqId = reqId,
                            serverId = serverId,
                            sessionId = sessionId
                        )
                    }
                }
            }
        }
    }
}
