package dev.hyperears.integration

import dev.hyperears.protocol.nicehck.NiceHckWireCodec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * ANC depth tiers exposed by the YuanDao OriG in vendor app under "选项".
 *
 * The wire protocol carries them as three distinct noise modes (`0x02`, `0x03`, `0x10`) rather
 * than a separate depth byte, so the tier is a model-specific feature layered on the standard
 * [NoiseMode.ANC] branch. Level is only meaningful while the device reports ANC; the other modes
 * report no current tier.
 */
@Serializable
enum class YuanDaoAncLevel {
    @SerialName("normal")
    NORMAL,

    @SerialName("deep")
    DEEP,

    @SerialName("experimental")
    EXPERIMENTAL,
}

/** Wire mode for one tier; the vendor app's "普通/深度/实验性" maps to these three values. */
fun YuanDaoAncLevel.toWireMode(): NiceHckWireCodec.NoiseMode = when (this) {
    YuanDaoAncLevel.NORMAL -> NiceHckWireCodec.NoiseMode.ANC
    YuanDaoAncLevel.DEEP -> NiceHckWireCodec.NoiseMode.DEEP_ANC
    YuanDaoAncLevel.EXPERIMENTAL -> NiceHckWireCodec.NoiseMode.EXPERIMENTAL_ANC
}

/** Current and supported ANC tier for the active session; null when the device is not in ANC. */
@Serializable
@SerialName("yuandao.orig_in.anc_level")
data class YuanDaoAncLevelFeatureState(
    val current: YuanDaoAncLevel?,
    val supported: Set<YuanDaoAncLevel>,
) : DeviceFeatureState {
    @Transient
    override val featureId: String = FEATURE_ID

    companion object {
        const val FEATURE_ID = "yuandao.orig_in.anc_level"

        val ALL_TIERS: Set<YuanDaoAncLevel> = YuanDaoAncLevel.entries.toSet()
    }
}

/** YuanDao-owned requests stay outside the common three-state control family. */
@Serializable
sealed interface YuanDaoControlRequest : ControlRequest {
    @Serializable
    @SerialName("yuandao.orig_in.set_anc_level")
    data class SetAncLevel(
        val level: YuanDaoAncLevel,
    ) : YuanDaoControlRequest
}
