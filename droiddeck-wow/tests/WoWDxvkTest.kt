package com.droiddeck.launcher.wow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The exact `DXVK_CONFIG` string the store writes for the cooling profile and the frame-rate cap. */
class WoWDxvkTest {
    @Test
    fun `standard without a cap writes nothing`() {
        assertNull(dxvkConfig(cooling = false, frameCap = 0))
    }

    @Test
    fun `a cap alone is the only entry`() {
        assertEquals("dxgi.maxFrameRate=60", dxvkConfig(cooling = false, frameCap = 60))
    }

    @Test
    fun `cooling and a cap are one comma separated value`() {
        assertEquals(
            "dxvk.cachedDynamicResources=c,dxvk.maxFrameLatency=1,dxgi.maxFrameRate=60",
            dxvkConfig(cooling = true, frameCap = 60),
        )
    }

    @Test
    fun `cooling without a cap keeps no frame rate`() {
        val config = dxvkConfig(cooling = true, frameCap = 0)
        assertEquals("dxvk.cachedDynamicResources=c,dxvk.maxFrameLatency=1", config)
    }
}
