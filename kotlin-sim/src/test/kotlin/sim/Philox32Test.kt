package sim

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class Philox32Test {

    @Test
    fun `same key produces identical draw across different policy evaluations`() {
        val policyADraw = Philox32.uniform01(
            masterSeed = 20261206L,
            outerIdx = 7,
            innerIdx = 3,
            nightSlotIdx = 12,
            stepIdx = 49,
            channelId = 1
        )
        val policyBDraw = Philox32.uniform01(
            masterSeed = 20261206L,
            outerIdx = 7,
            innerIdx = 3,
            nightSlotIdx = 12,
            stepIdx = 49,
            channelId = 1
        )
        assertEquals(policyADraw, policyBDraw)
        assertTrue(policyADraw > 0.0 && policyADraw < 1.0, "Expected open interval (0, 1), got $policyADraw")
    }

    @Test
    fun `different innerIdx produces distinct draws`() {
        val draws = (0 until 25).map { inner ->
            Philox32.uniform01(
                masterSeed = 20261206L,
                outerIdx = 2,
                innerIdx = inner,
                nightSlotIdx = 5,
                stepIdx = 18,
                channelId = 0
            )
        }.toSet()
        assertEquals(25, draws.size, "All 25 inner draws must be distinct")
    }

    @Test
    fun `inserting extra draw on one step or channel never shifts downstream draws`() {
        val baselineStep49 = Philox32.uniform01(42L, outerIdx = 1, innerIdx = 4, nightSlotIdx = 9, stepIdx = 49, channelId = 0)

        // Policy A triggers a rescue draw on step 48 channel 2; Policy B does not
        val extraRescueDraw = Philox32.uniform01(42L, outerIdx = 1, innerIdx = 4, nightSlotIdx = 9, stepIdx = 48, channelId = 2)
        val afterExtraStep49 = Philox32.uniform01(42L, outerIdx = 1, innerIdx = 4, nightSlotIdx = 9, stepIdx = 49, channelId = 0)

        assertNotEquals(extraRescueDraw, afterExtraStep49)
        assertEquals(baselineStep49, afterExtraStep49)
    }

    @Test
    fun `uniform01 has mean near 0_5 across 10000 counter draws`() {
        var sum = 0.0
        val n = 10_000
        for (i in 0 until n) {
            val u = Philox32.uniform01(99L, outerIdx = 0, innerIdx = i % 25, nightSlotIdx = (i / 25) % 28, stepIdx = i / 700, channelId = i % 3)
            assertTrue(u >= 0.0 && u < 1.0)
            sum += u
        }
        assertTrue(abs(sum / n - 0.5) < 0.015, "Sample mean ${sum / n} drifted from 0.5")
    }
}
