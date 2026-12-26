package com.rsps1008.fxxklocation.util

/** Minimal Open Location Code decoder for full and nearby short Plus Codes. */
internal object PlusCode {
    private const val ALPHABET = "23456789CFGHJMPQRVWX"
    private const val SEPARATOR = '+'
    private const val SEPARATOR_POSITION = 8
    private const val MAX_CODE_DIGITS = 15
    private val pairResolutions = doubleArrayOf(20.0, 1.0, 0.05, 0.0025, 0.000125)

    data class Coordinates(val latitude: Double, val longitude: Double)

    fun decode(input: String, referenceLatitude: Double, referenceLongitude: Double): Coordinates? {
        val code = input.uppercase().filterNot(Char::isWhitespace)
        val separator = code.indexOf(SEPARATOR)
        if (!isValid(code, separator)) return null
        if (separator < SEPARATOR_POSITION) {
            return recoverShortCode(code, separator, referenceLatitude, referenceLongitude)
        }
        // The first pair represents latitude in [0, 180) and longitude in [0, 360).
        if (ALPHABET.indexOf(code[0]) >= 9 || ALPHABET.indexOf(code[1]) >= 18) return null
        return decodeArea(code)
    }

    private fun isValid(code: String, separator: Int): Boolean {
        if (separator < 0 || separator != code.lastIndexOf(SEPARATOR) ||
            separator > SEPARATOR_POSITION || separator % 2 != 0 || code.length == 1
        ) return false

        val suffixLength = code.length - separator - 1
        if (suffixLength == 1) return false

        val paddingStart = code.indexOf('0')
        if (paddingStart >= 0) {
            return separator == SEPARATOR_POSITION && suffixLength == 0 &&
                paddingStart in 2..6 && paddingStart % 2 == 0 &&
                code.take(paddingStart).all { it in ALPHABET } &&
                code.substring(paddingStart, separator).all { it == '0' }
        }
        return code.all { it == SEPARATOR || it in ALPHABET }
    }

    private fun recoverShortCode(
        code: String,
        separator: Int,
        referenceLatitude: Double,
        referenceLongitude: Double
    ): Coordinates? {
        if (!referenceLatitude.isFinite() || !referenceLongitude.isFinite() ||
            referenceLatitude !in -90.0..90.0 || referenceLongitude !in -180.0..180.0
        ) return null

        val missingDigits = SEPARATOR_POSITION - separator
        val normalizedLongitude = normalizeLongitude(referenceLongitude)
        val referenceCode = encodePrefix(referenceLatitude, normalizedLongitude, missingDigits)
        val area = decodeArea(referenceCode + code)
        val prefixPrecision = Math.pow(20.0, 2.0 - missingDigits / 2.0)
        var latitude = area.latitude
        var longitude = area.longitude
        if (latitude - referenceLatitude > prefixPrecision / 2 && latitude - prefixPrecision >= -90.0) {
            latitude -= prefixPrecision
        } else if (referenceLatitude - latitude > prefixPrecision / 2 && latitude + prefixPrecision <= 90.0) {
            latitude += prefixPrecision
        }
        if (longitude - normalizedLongitude > prefixPrecision / 2) longitude -= prefixPrecision
        else if (normalizedLongitude - longitude > prefixPrecision / 2) longitude += prefixPrecision
        return Coordinates(latitude, normalizeLongitude(longitude))
    }

    private fun encodePrefix(latitude: Double, longitude: Double, digitCount: Int): String {
        var latValue = latitude.coerceIn(-90.0, 90.0 - 1e-12) + 90.0
        var lngValue = longitude + 180.0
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

    private fun normalizeLongitude(longitude: Double): Double = when {
        longitude >= 180.0 -> longitude - 360.0
        longitude < -180.0 -> longitude + 360.0
        else -> longitude
    }

    private fun decodeArea(code: String): Coordinates {
        val digits = code.filter { it != SEPARATOR && it != '0' }.take(MAX_CODE_DIGITS)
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
        return Coordinates(latitude + latResolution / 2.0, longitude + lngResolution / 2.0)
    }
}
