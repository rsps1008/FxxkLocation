package com.rsps1008.fxxklocation.util

/** Minimal Open Location Code decoder for full and nearby short Plus Codes. */
internal object PlusCode {
    private const val ALPHABET = "23456789CFGHJMPQRVWX"
    private const val SEPARATOR = '+'
    private const val SEPARATOR_POSITION = 8
    private val pairResolutions = doubleArrayOf(20.0, 1.0, 0.05, 0.0025, 0.000125)

    data class Coordinates(val latitude: Double, val longitude: Double)

    fun decode(input: String, referenceLatitude: Double, referenceLongitude: Double): Coordinates? {
        val code = input.uppercase().filterNot(Char::isWhitespace)
        if (!isValid(code)) return null

        val separator = code.indexOf(SEPARATOR)
        val fullCode = if (separator == SEPARATOR_POSITION) {
            code
        } else {
            recoverShortCode(code, referenceLatitude, referenceLongitude) ?: return null
        }
        return decodeFull(fullCode)
    }

    private fun isValid(code: String): Boolean {
        val separator = code.indexOf(SEPARATOR)
        if (separator < 0 || separator != code.lastIndexOf(SEPARATOR) ||
            separator < 2 || separator > SEPARATOR_POSITION || separator % 2 != 0 ||
            code.length < separator + 3 || code.length > SEPARATOR_POSITION + 1 + 7
        ) return false

        val significant = code.filterNot { it == SEPARATOR }
        if (significant.length < 4 || significant.any { ALPHABET.indexOf(it) < 0 }) return false
        if (separator == SEPARATOR_POSITION) return significant.length >= 4
        return separator <= 6 && significant.length >= 4
    }

    private fun recoverShortCode(code: String, referenceLatitude: Double, referenceLongitude: Double): String? {
        if (!referenceLatitude.isFinite() || !referenceLongitude.isFinite() ||
            referenceLatitude !in -90.0..90.0 || referenceLongitude !in -180.0..180.0
        ) return null

        val missingDigits = SEPARATOR_POSITION - code.indexOf(SEPARATOR)
        val referenceCode = encodePrefix(referenceLatitude, referenceLongitude, missingDigits)
        val recovered = referenceCode + code
        val area = decodeArea(recovered) ?: return null
        val prefixPrecision = Math.pow(20.0, 2.0 - missingDigits / 2.0)
        var latitude = area.latitude
        var longitude = area.longitude
        if (latitude - referenceLatitude > prefixPrecision / 2 && latitude - prefixPrecision >= -90.0) {
            latitude -= prefixPrecision
        } else if (referenceLatitude - latitude > prefixPrecision / 2 && latitude + prefixPrecision <= 90.0) {
            latitude += prefixPrecision
        }
        if (longitude - referenceLongitude > prefixPrecision / 2) longitude -= prefixPrecision
        else if (referenceLongitude - longitude > prefixPrecision / 2) longitude += prefixPrecision

        // Re-encode the adjusted center's prefix to retain the selected neighboring code area.
        val adjustedPrefix = encodePrefix(latitude, longitude, missingDigits)
        return adjustedPrefix + code
    }

    private fun encodePrefix(latitude: Double, longitude: Double, digitCount: Int): String {
        var latValue = latitude.coerceIn(-90.0, 90.0 - 1e-12) + 90.0
        var lngValue = ((longitude + 180.0) % 360.0 + 360.0) % 360.0
        return buildString {
            for (i in 0 until digitCount / 2) {
                val resolution = pairResolutions[i]
                val latDigit = (latValue / resolution).toInt().coerceIn(0, 19)
                val lngDigit = (lngValue / resolution).toInt().coerceIn(0, 19)
                append(ALPHABET[latDigit])
                append(ALPHABET[lngDigit])
                latValue -= latDigit * resolution
                lngValue -= lngDigit * resolution
            }
        }
    }

    private fun decodeFull(code: String): Coordinates? = decodeArea(code)?.let {
        Coordinates(it.latitude, it.longitude)
    }

    private data class Area(val latitude: Double, val longitude: Double)

    private fun decodeArea(code: String): Area? {
        val digits = code.replace(SEPARATOR.toString(), "")
        var latitude = -90.0
        var longitude = -180.0
        var pairIndex = 0
        while (pairIndex + 1 < minOf(digits.length, 10)) {
            val resolution = pairResolutions[pairIndex / 2]
            latitude += ALPHABET.indexOf(digits[pairIndex]) * resolution
            longitude += ALPHABET.indexOf(digits[pairIndex + 1]) * resolution
            pairIndex += 2
        }

        var latResolution = pairResolutions[(pairIndex / 2 - 1).coerceAtLeast(0)]
        var lngResolution = latResolution
        var gridIndex = 10
        while (gridIndex < digits.length) {
            latResolution /= 5.0
            lngResolution /= 4.0
            val value = ALPHABET.indexOf(digits[gridIndex])
            latitude += (value / 4) * latResolution
            longitude += (value % 4) * lngResolution
            gridIndex++
        }
        return Area(latitude + latResolution / 2.0, longitude + lngResolution / 2.0)
    }
}
