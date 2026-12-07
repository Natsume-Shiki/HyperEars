package dev.hyperears.protocol.nicehck

import org.junit.Assert.assertEquals
import org.junit.Test

class NiceHckWireCodecTest {
    @Test
    fun commandsAndFragmentedResponsesUseLittleEndianLengthAndOpcode() {
        assertEquals("4E 03 00 00 05 00", NiceHckWireCodec.queryBattery.hex())
        assertEquals("4E 05 00 00 01 02 11 00", NiceHckWireCodec.setNoiseMode(NiceHckWireCodec.NoiseMode.WIND).hex())

        val battery = NiceHckWireCodec.command(0x0005, byteArrayOf(90, 82, 0))
        val noise = NiceHckWireCodec.command(0x0101, byteArrayOf(0x11))
        val decoder = NiceHckWireCodec.Decoder()
        assertEquals(emptyList<NiceHckWireCodec.Frame>(), decoder.offer(battery.take(4).toByteArray()))

        val frames = decoder.offer(battery.drop(4).toByteArray() + noise)
        assertEquals(2, frames.size)
        assertEquals(
            NiceHckWireCodec.BatteryState(90, 82, null),
            NiceHckWireCodec.parseBattery(frames[0]),
        )
        assertEquals(
            NiceHckWireCodec.NoiseMode.WIND,
            NiceHckWireCodec.parseNoiseMode(frames[1]),
        )
    }

    @Test
    fun ancDepthTiersRoundTripAsDistinctWireModes() {
        assertEquals(
            "4E 05 00 00 01 02 03 00",
            NiceHckWireCodec.setNoiseMode(NiceHckWireCodec.NoiseMode.DEEP_ANC).hex(),
        )
        assertEquals(
            "4E 05 00 00 01 02 10 00",
            NiceHckWireCodec.setNoiseMode(NiceHckWireCodec.NoiseMode.EXPERIMENTAL_ANC).hex(),
        )

        val decoder = NiceHckWireCodec.Decoder()
        val normal = decoder.offer(NiceHckWireCodec.command(0x0101, byteArrayOf(0x02)))
        val deep = decoder.offer(NiceHckWireCodec.command(0x0101, byteArrayOf(0x03)))
        val experimental = decoder.offer(NiceHckWireCodec.command(0x0101, byteArrayOf(0x10)))
        assertEquals(NiceHckWireCodec.NoiseMode.ANC, NiceHckWireCodec.parseNoiseMode(normal.single()))
        assertEquals(NiceHckWireCodec.NoiseMode.DEEP_ANC, NiceHckWireCodec.parseNoiseMode(deep.single()))
        assertEquals(
            NiceHckWireCodec.NoiseMode.EXPERIMENTAL_ANC,
            NiceHckWireCodec.parseNoiseMode(experimental.single()),
        )
    }

    private fun ByteArray.hex(): String =
        joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
