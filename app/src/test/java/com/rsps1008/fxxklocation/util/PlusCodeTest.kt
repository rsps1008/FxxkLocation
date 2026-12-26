package com.rsps1008.fxxklocation.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PlusCodeTest {
    @Test
    fun decodesPaddedAndEightDigitFullCodes() {
        assertCoordinates(20.375, 2.775, PlusCode.decode("7FG49Q00+", 0.0, 0.0))
        assertCoordinates(20.37125, 2.78125, PlusCode.decode("7FG49QCJ+", 0.0, 0.0))
        assertNotNull(PlusCode.decode("6GCR0000+", 0.0, 0.0))
    }

    @Test
    fun rejectsInvalidFullCodesAndMalformedPadding() {
        val invalidCodes = listOf(
            "XXXXXXXX+XX", "XC222222+22", "2X222222+22",
            "84900000+", "8FWC2300+G6", "8FWC2345+G", "WC2300+", "+"
        )
        invalidCodes.forEach { code -> assertNull(code, PlusCode.decode(code, 0.0, 0.0)) }
    }

    @Test
    fun recoversShortCodesIncludingAnEmptyPrefixOrSuffix() {
        // Cases from Google's Open Location Code recovery vectors.
        assertSameArea("9C3W9QCJ+2VX", "+2VX", 51.3701125, -1.217765625)
        assertSameArea("8FJFW222+", "22+", 42.899, 9.012)
        assertSameArea("8FRCXGGG+GG", "XGGG+GG", 47.026, 8.526)
        assertSameArea("CFX22222+22", "2222+22", 89.6, 0.0)
    }

    @Test
    fun normalizesShortCodeRecoveryAcrossTheDateLine() {
        assertSameArea("6VGX2X2X+2X", "2X+2X", 0.0, -179.9999)
    }

    @Test
    fun retainsFifteenDigitsOfPrecisionAndValidatesTheRest() {
        assertSameArea("849VGJQF+VX7QR3J", "849VGJQF+VX7QR3JW", 0.0, 0.0)
        assertNull(PlusCode.decode("849VGJQF+VX7QR3JU", 0.0, 0.0))
    }

    private fun assertSameArea(full: String, short: String, latitude: Double, longitude: Double) {
        val expected = requireNotNull(PlusCode.decode(full, latitude, longitude))
        assertCoordinates(expected.latitude, expected.longitude, PlusCode.decode(short, latitude, longitude))
    }

    private fun assertCoordinates(latitude: Double, longitude: Double, actual: PlusCode.Coordinates?) {
        requireNotNull(actual)
        assertEquals(latitude, actual.latitude, 1e-9)
        assertEquals(longitude, actual.longitude, 1e-9)
    }
}
