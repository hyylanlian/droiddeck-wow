package com.droiddeck.launcher.wow

import org.junit.Assert.assertEquals
import org.junit.Test

class WoWResolutionTest {
    @Test
    fun fit720MatchesWowForever() {
        assertEquals(1424 to 648, fitRenderSize(1280, 720, 1584, 720))
        assertEquals(1280 to 720, fitRenderSize(1280, 720, 1280, 720))
        assertEquals(1280 to 720, fitRenderSize(1280, 720, 1920, 1080))
    }

    @Test
    fun fit720IsPersisted() {
        assertEquals(WoWResolution.FIT_720, WoWResolution.of("fit720"))
    }
}
