package com.agymobile

import androidx.core.app.NotificationCompat
import com.agymobile.data.security.AesGcmCodec
import com.agymobile.model.PendingPermission
import com.agymobile.model.PermissionOption
import com.agymobile.model.RiskLevel
import com.agymobile.service.PermissionActionReceiver
import com.agymobile.service.PermissionNotificationPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator

class NotificationRiskPolicyAndCryptoTest {

    private fun samplePermission(riskLevel: RiskLevel): PendingPermission = PendingPermission(
        reqId = "req_42",
        sessionId = "sess_1",
        serverId = "srv_1",
        toolName = if (riskLevel == RiskLevel.HIGH) "run_command" else "edit_file",
        title = if (riskLevel == RiskLevel.HIGH) "执行 Shell 命令" else "修改源代码文件",
        summary = if (riskLevel == RiskLevel.HIGH) "删除构建目录" else "编辑 Main.kt",
        commandOrPath = if (riskLevel == RiskLevel.HIGH) "rm -rf build/" else "src/Main.kt",
        diffPreview = null,
        riskLevel = riskLevel,
        options = listOf(
            PermissionOption(optionId = "allow_once", label = "允许一次", kind = "allow_once"),
            PermissionOption(optionId = "reject_once", label = "拒绝", kind = "reject_once")
        )
    )

    @Test
    fun `high risk notification NEVER exposes one-tap allow action and enforces private lockscreen visibility`() {
        val highPerm = samplePermission(RiskLevel.HIGH)
        val plan = PermissionNotificationPolicy.plan(highPerm, hideLowRiskOnLockscreen = false)

        assertEquals(PermissionNotificationPolicy.CHANNEL_PERM_HIGH, plan.channelId)
        assertTrue(plan.isHighRisk)
        assertFalse(plan.showInlineAllowAction)
        assertNull(plan.allowOptionId)
        assertFalse(plan.showInlineRejectAction)
        assertNull(plan.rejectOptionId)
        assertTrue(plan.showOpenAppReviewAction)
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, plan.lockscreenVisibility)
    }

    @Test
    fun `low risk notification exposes inline allow and reject actions and respects lockscreen privacy setting`() {
        val lowPerm = samplePermission(RiskLevel.LOW)

        val privatePlan = PermissionNotificationPolicy.plan(lowPerm, hideLowRiskOnLockscreen = true)
        assertEquals(PermissionNotificationPolicy.CHANNEL_PERM_LOW, privatePlan.channelId)
        assertFalse(privatePlan.isHighRisk)
        assertTrue(privatePlan.showInlineAllowAction)
        assertEquals("allow_once", privatePlan.allowOptionId)
        assertTrue(privatePlan.showInlineRejectAction)
        assertEquals("reject_once", privatePlan.rejectOptionId)
        assertFalse(privatePlan.showOpenAppReviewAction)
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, privatePlan.lockscreenVisibility)

        val publicPlan = PermissionNotificationPolicy.plan(lowPerm, hideLowRiskOnLockscreen = false)
        assertEquals(NotificationCompat.VISIBILITY_PUBLIC, publicPlan.lockscreenVisibility)
    }

    @Test
    fun `unknown or missing risk levels fail closed to HIGH`() {
        assertEquals(RiskLevel.LOW, RiskLevel.fromWire("low"))
        assertEquals(RiskLevel.LOW, RiskLevel.fromWire("LOW"))
        assertEquals(RiskLevel.HIGH, RiskLevel.fromWire("high"))
        assertEquals(RiskLevel.HIGH, RiskLevel.fromWire("medium"))
        assertEquals(RiskLevel.HIGH, RiskLevel.fromWire("unknown"))
        assertEquals(RiskLevel.HIGH, RiskLevel.fromWire(""))
        assertEquals(RiskLevel.HIGH, RiskLevel.fromWire(null))
    }

    @Test
    fun `AES-256-GCM codec roundtrips tokens with fresh IVs and rejects tampering`() {
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        val key = keyGen.generateKey()

        val token = "agy_bridge_live_secret_token_9f8e7d6c"
        val enc1 = AesGcmCodec.encrypt(key, token)
        val enc2 = AesGcmCodec.encrypt(key, token)

        // Randomized IVs produce distinct ciphertexts for identical plaintext
        assertNotEquals(enc1, enc2)
        assertEquals(token, AesGcmCodec.decrypt(key, enc1))
        assertEquals(token, AesGcmCodec.decrypt(key, enc2))

        // Tampering with ciphertext must fail GCM authentication tag verification
        val rawBytes = Base64.getDecoder().decode(enc1)
        rawBytes[rawBytes.lastIndex] = (rawBytes.last().toInt() xor 0xFF).toByte()
        val tampered = Base64.getEncoder().encodeToString(rawBytes)
        try {
            AesGcmCodec.decrypt(key, tampered)
            fail("Expected AEADBadTagException on tampered ciphertext")
        } catch (_: AEADBadTagException) {
            // Expected
        }
    }

    @Test
    fun `broadcast receiver goAsync timeout stays strictly below 10s ANR window`() {
        assertTrue(PermissionActionReceiver.ACTION_TIMEOUT_MS in 1_000L..9_000L)
    }
}
