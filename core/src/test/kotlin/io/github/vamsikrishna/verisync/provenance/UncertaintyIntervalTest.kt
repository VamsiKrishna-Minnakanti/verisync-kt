package io.github.vamsikrishna.verisync.provenance

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class UncertaintyIntervalTest {

    @Test
    fun `compounds portion mass uncertainty with nutritional density uncertainty`() {
        // 200g (±20% => [160, 200, 240]) × 250 kcal/100g (±10% => [225, 250, 275]) / 100
        val grams = UncertaintyInterval.fromNonNegativeMargin(200.0, 0.20)
        val kcalPer100g = UncertaintyInterval.fromNonNegativeMargin(250.0, 0.10)

        val totalKcal = grams.multiplyNonNegative(kcalPer100g).scale(1.0 / 100.0)

        assertEquals(360.0, totalKcal.lower, 1e-9)
        assertEquals(500.0, totalKcal.expected, 1e-9)
        assertEquals(660.0, totalKcal.upper, 1e-9)
        assertEquals(0.30, totalKcal.relativeHalfWidth, 1e-9)
    }

    @Test
    fun `exact interval has zero relative uncertainty and adds cleanly with uncertain interval`() {
        val exactOil = UncertaintyInterval.exact(40.0)
        val aiMeal = UncertaintyInterval.fromNonNegativeMargin(400.0, 0.25)

        val combined = exactOil + aiMeal

        assertEquals(0.0, exactOil.relativeHalfWidth, 1e-9)
        assertEquals(340.0, combined.lower, 1e-9)
        assertEquals(440.0, combined.expected, 1e-9)
        assertEquals(540.0, combined.upper, 1e-9)
    }

    @Test
    fun `rejects invalid inverted bounds`() {
        assertThrows(IllegalArgumentException::class.java) {
            UncertaintyInterval(lower = 120.0, expected = 100.0, upper = 150.0)
        }
    }
}
