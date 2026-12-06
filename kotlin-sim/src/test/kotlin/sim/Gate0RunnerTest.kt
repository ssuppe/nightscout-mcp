package sim

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Gate0RunnerTest {

    @Test
    fun `evaluateMetricPassRule enforces 3-of-4 folds inside 10-90 predictive interval and reports miss direction`() {
        val passingFolds = listOf(
            FoldMetricCheck(0, observed = 22.0, simP10 = 19.0, simP50 = 21.5, simP90 = 24.0), // inside
            FoldMetricCheck(1, observed = 25.0, simP10 = 20.0, simP50 = 23.0, simP90 = 26.0), // inside
            FoldMetricCheck(2, observed = 27.5, simP10 = 20.0, simP50 = 22.5, simP90 = 25.0), // miss: sim under-predicts
            FoldMetricCheck(3, observed = 21.0, simP10 = 18.0, simP50 = 21.0, simP90 = 24.0)  // inside
        )
        val passSummary = Gate0Scorer.scoreMetric("total_insulin_u", passingFolds)
        assertEquals(3, passSummary.foldsInside10to90)
        assertTrue(passSummary.passed)
        assertEquals("BALANCED", passSummary.missDirection)

        val failingFolds = listOf(
            FoldMetricCheck(0, observed = 28.0, simP10 = 19.0, simP50 = 21.5, simP90 = 24.0), // miss high
            FoldMetricCheck(1, observed = 29.0, simP10 = 20.0, simP50 = 23.0, simP90 = 26.0), // miss high
            FoldMetricCheck(2, observed = 27.5, simP10 = 20.0, simP50 = 22.5, simP90 = 25.0), // miss high
            FoldMetricCheck(3, observed = 21.0, simP10 = 18.0, simP50 = 21.0, simP90 = 24.0)  // inside
        )
        val failSummary = Gate0Scorer.scoreMetric("total_insulin_u", failingFolds)
        assertEquals(1, failSummary.foldsInside10to90)
        assertFalse(failSummary.passed)
        assertEquals("SIM_UNDER_PREDICTS", failSummary.missDirection)
    }

    @Test
    fun `quantile computes linear interpolated percentiles accurately`() {
        val vals = listOf(10.0, 20.0, 30.0, 40.0, 50.0)
        assertEquals(14.0, Gate0Scorer.quantile(vals, 0.10), 1e-6)
        assertEquals(30.0, Gate0Scorer.quantile(vals, 0.50), 1e-6)
        assertEquals(46.0, Gate0Scorer.quantile(vals, 0.90), 1e-6)
    }
}
