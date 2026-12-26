package com.rsps1008.fxxklocation.service

import com.rsps1008.fxxklocation.data.model.LocationData
import org.junit.Assert.assertEquals
import org.junit.Test

class MockAltitudeTest {
    private val previous = LocationData(25.0, 121.0, 10.0)
    private val calculated = LocationData(25.00001, 121.0, 10.15)

    @Test
    fun keepsCalculatedDriftWhenAltitudeSettingsAreUnchanged() {
        assertEquals(calculated, preserveUpdatedAltitude(calculated, previous, previous))
    }

    @Test
    fun appliesNewAltitudeWithoutDiscardingCalculatedCoordinates() {
        val changed = previous.copy(altitude = 30.0)
        assertEquals(calculated.copy(altitude = 30.0), preserveUpdatedAltitude(calculated, previous, changed))
    }
}
