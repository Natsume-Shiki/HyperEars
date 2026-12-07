package dev.hyperears.hook

import dev.hyperears.integration.DeviceFeatureSnapshot
import dev.hyperears.integration.DeviceLifecycle
import dev.hyperears.integration.EarbudState
import dev.hyperears.integration.NoiseMode
import dev.hyperears.integration.NoiseModeFeatureState
import dev.hyperears.integration.PrivateTransportState
import dev.hyperears.integration.ProtocolHandshakeState
import dev.hyperears.integration.StandardControlRequest
import dev.hyperears.integration.SystemProfileState
import dev.hyperears.integration.YuanDaoAncLevel
import dev.hyperears.integration.YuanDaoAncLevelFeatureState
import dev.hyperears.integration.YuanDaoControlRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YuanDaoFourModeCardPolicyTest {
    @Test
    fun depthTierIsCurrentOnlyOnTheAncBranch() {
        val anc = YuanDaoFourModeCardPolicy.render(
            state(NoiseMode.ANC, YuanDaoAncLevel.DEEP),
        )
        assertEquals(NoiseMode.ANC, anc.mode)
        assertEquals(YuanDaoAncLevel.DEEP, anc.level)
        assertTrue(anc.depthEnabled)
        assertTrue(anc.depthVisible)

        val wind = YuanDaoFourModeCardPolicy.render(
            state(NoiseMode.WIND, YuanDaoAncLevel.DEEP),
        )
        assertEquals(NoiseMode.WIND, wind.mode)
        assertFalse(wind.depthEnabled)
        assertFalse("The tier row stays collapsed outside ANC", wind.depthVisible)
        assertNull(
            YuanDaoFourModeCardPolicy.levelRequest(
                state(NoiseMode.WIND, YuanDaoAncLevel.DEEP),
                YuanDaoAncLevel.NORMAL,
            ),
        )
        assertEquals(
            "A reported tier stays visible so returning to ANC resumes it",
            YuanDaoAncLevel.DEEP,
            wind.level,
        )
    }

    @Test
    fun depthRowCollapsesWhileDisconnected() {
        val disconnected = YuanDaoFourModeCardPolicy.render(
            state(NoiseMode.ANC, YuanDaoAncLevel.DEEP, active = false),
        )
        assertFalse(disconnected.depthVisible)
        assertFalse(disconnected.depthEnabled)
    }

    @Test
    fun enteringAncWithoutAReportedTierUsesNormal() {
        assertEquals(
            YuanDaoControlRequest.SetAncLevel(YuanDaoAncLevel.NORMAL),
            YuanDaoFourModeCardPolicy.modeRequest(state(NoiseMode.OFF), NoiseMode.ANC),
        )
    }

    @Test
    fun enteringAncResumesTheReportedTierAndSkipsRedundantWrites() {
        assertEquals(
            YuanDaoControlRequest.SetAncLevel(YuanDaoAncLevel.EXPERIMENTAL),
            YuanDaoFourModeCardPolicy.modeRequest(
                state(NoiseMode.TRANSPARENCY, YuanDaoAncLevel.EXPERIMENTAL),
                NoiseMode.ANC,
            ),
        )
        assertNull(
            YuanDaoFourModeCardPolicy.modeRequest(
                state(NoiseMode.ANC, YuanDaoAncLevel.EXPERIMENTAL),
                NoiseMode.ANC,
            ),
        )
    }

    @Test
    fun plainModesStayOnTheStandardRequest() {
        assertEquals(
            StandardControlRequest.SetNoiseMode(NoiseMode.WIND),
            YuanDaoFourModeCardPolicy.modeRequest(state(NoiseMode.ANC), NoiseMode.WIND),
        )
        assertEquals(
            StandardControlRequest.SetNoiseMode(NoiseMode.OFF),
            YuanDaoFourModeCardPolicy.modeRequest(state(NoiseMode.TRANSPARENCY), NoiseMode.OFF),
        )
    }

    @Test
    fun depthChangeIsSentOnlyWhileAncIsActive() {
        assertEquals(
            YuanDaoControlRequest.SetAncLevel(YuanDaoAncLevel.DEEP),
            YuanDaoFourModeCardPolicy.levelRequest(
                state(NoiseMode.ANC, YuanDaoAncLevel.NORMAL),
                YuanDaoAncLevel.DEEP,
            ),
        )
        assertNull(
            YuanDaoFourModeCardPolicy.levelRequest(
                state(NoiseMode.ANC, YuanDaoAncLevel.DEEP),
                YuanDaoAncLevel.DEEP,
            ),
        )
        assertNull(
            YuanDaoFourModeCardPolicy.levelRequest(
                state(NoiseMode.ANC, YuanDaoAncLevel.NORMAL, active = false),
                YuanDaoAncLevel.DEEP,
            ),
        )
    }

    private fun state(
        mode: NoiseMode?,
        level: YuanDaoAncLevel? = null,
        active: Boolean = true,
    ): EarbudState {
        var features = DeviceFeatureSnapshot()
        mode?.let { features = features.update(NoiseModeFeatureState(it)) }
        level?.let {
            features = features.update(
                YuanDaoAncLevelFeatureState(
                    current = it,
                    supported = YuanDaoAncLevelFeatureState.ALL_TIERS,
                ),
            )
        }
        return EarbudState(
            lifecycle = DeviceLifecycle(
                systemProfile = if (active) {
                    SystemProfileState.CONNECTED
                } else {
                    SystemProfileState.DISCONNECTED
                },
                privateTransport = PrivateTransportState.CONNECTED,
                protocolHandshake = ProtocolHandshakeState.CONFIRMED,
            ),
            features = features,
        )
    }
}
