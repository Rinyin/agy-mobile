package com.agymobile.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import kotlin.math.round

/**
 * Official Antigravity model quota, subscription tier, and AI credits snapshot
 * returned by `GET /api/v1/quota`.
 */
@Immutable
@Serializable
data class QuotaSnapshot(
    @SerialName("available")
    val available: Boolean = false,
    @SerialName("unavailable_reason")
    val unavailableReason: String = "",
    @SerialName("tier")
    val tier: QuotaTier? = null,
    @SerialName("description")
    val description: String = "",
    @SerialName("groups")
    val groups: List<QuotaGroup> = emptyList(),
    @SerialName("credits")
    val credits: QuotaCredits = QuotaCredits(),
    @SerialName("fetched_at")
    val fetchedAt: String = ""
)

@OptIn(ExperimentalSerializationApi::class)
@Immutable
@Serializable
data class QuotaTier(
    @SerialName("name")
    val name: String = "",
    @SerialName("id")
    val id: String = "",
    @SerialName("upgrade_uri")
    @JsonNames("upgradeUri")
    val upgradeUri: String = ""
)

@Immutable
@Serializable
data class QuotaGroup(
    @SerialName("name")
    val name: String = "",
    @SerialName("description")
    val description: String = "",
    @SerialName("buckets")
    val buckets: List<QuotaBucket> = emptyList()
)

@Immutable
@Serializable
data class QuotaBucket(
    @SerialName("id")
    val id: String = "",
    @SerialName("name")
    val name: String = "",
    @SerialName("description")
    val description: String = "",
    @SerialName("window")
    val window: String = "",
    @SerialName("remaining_fraction")
    val remainingFraction: Double = 0.0,
    @SerialName("remaining_percent")
    val remainingPercent: Double = 0.0,
    @SerialName("reset_time")
    val resetTime: String = ""
) {
    val effectivePercent: Double
        get() = when {
            remainingPercent > 0.0 -> remainingPercent.coerceIn(0.0, 100.0)
            remainingFraction > 0.0 -> (round(remainingFraction.coerceIn(0.0, 1.0) * 1000.0) / 10.0).coerceIn(0.0, 100.0)
            else -> 0.0
        }

    val fraction: Float
        get() = when {
            remainingFraction > 0.0 -> remainingFraction.toFloat().coerceIn(0f, 1f)
            remainingPercent > 0.0 -> (remainingPercent / 100.0).toFloat().coerceIn(0f, 1f)
            else -> 0f
        }
}

@Immutable
@Serializable
data class QuotaCredits(
    @SerialName("available")
    val available: Boolean = false,
    @SerialName("remaining_credits")
    val remainingCredits: Double = 0.0
)
