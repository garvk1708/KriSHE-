/*
 * CalibrationUnitTest.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Unit tests verifying calibration offset clamping ([-10.0°C, +10.0°C]),
 * quarter-degree conversion arithmetic, and Celsius-to-Fahrenheit unit conversion.
 * Uses fixed VECTOR values.
 *
 * File: app/src/test/java/com/krishe/carbon/CalibrationUnitTest.kt
 */

package com.krishe.carbon

import com.krishe.carbon.data.KrisheSettings
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.roundToInt

class CalibrationUnitTest {

    @Test
    fun testOffsetClamping_WithinBounds_VECTOR() {
        assertEquals(0.0f, KrisheSettings.clampOffset(0.0f), 0.001f)
        assertEquals(5.5f, KrisheSettings.clampOffset(5.5f), 0.001f)
        assertEquals(-4.2f, KrisheSettings.clampOffset(-4.2f), 0.001f)
        assertEquals(10.0f, KrisheSettings.clampOffset(10.0f), 0.001f)
        assertEquals(-10.0f, KrisheSettings.clampOffset(-10.0f), 0.001f)
    }

    @Test
    fun testOffsetClamping_ExceedsBounds_ClampedToLimits_VECTOR() {
        assertEquals(10.0f, KrisheSettings.clampOffset(15.0f), 0.001f)
        assertEquals(-10.0f, KrisheSettings.clampOffset(-25.0f), 0.001f)
        assertEquals(10.0f, KrisheSettings.clampOffset(100.0f), 0.001f)
    }

    @Test
    fun testQuarterDegreeConversion_VECTOR() {
        // 25.0°C = 100 quarter-degrees
        assertEquals(100, (25.0f * 4.0f).roundToInt())
        assertEquals(25.0, 100 / 4.0, 0.001)

        // 0.25°C = 1 quarter-degree
        assertEquals(1, (0.25f * 4.0f).roundToInt())
        assertEquals(0.25, 1 / 4.0, 0.001)

        // 1023.75°C = 4095 quarter-degrees (MAX6675 max scale)
        assertEquals(4095, (1023.75f * 4.0f).roundToInt())
        assertEquals(1023.75, 4095 / 4.0, 0.001)
    }

    @Test
    fun testCelsiusToFahrenheitConversion_VECTOR() {
        fun toF(c: Float) = (c * 9.0f / 5.0f) + 32.0f

        // 0°C -> 32°F
        assertEquals(32.0f, toF(0.0f), 0.001f)

        // 100°C -> 212°F
        assertEquals(212.0f, toF(100.0f), 0.001f)

        // -40°C -> -40°F
        assertEquals(-40.0f, toF(-40.0f), 0.001f)

        // 500°C -> 932°F
        assertEquals(932.0f, toF(500.0f), 0.001f)
    }
}
