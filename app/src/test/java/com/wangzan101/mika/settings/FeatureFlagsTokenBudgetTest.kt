package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.usage.TokenBudgetLimits
import com.wangzan101.mika.settings.FeatureFlags.LimitChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FeatureFlagsTokenBudgetTest {
    private fun flags() = FeatureFlags(FeatureFlagsCapsuleTest.MemoryPrefs())

    @Test fun defaultsToUnlimitedAndCanBeCleared() {
        val f = flags()
        assertNull(f.taskTokenBudget())
        f.setTaskTokenBudget(500_000)
        assertEquals(500_000L, f.taskTokenBudget())
        f.setTaskTokenBudget(null)
        assertNull(f.taskTokenBudget())
    }

    @Test fun acceptsBothBoundsAndRejectsValuesOutsideThem() {
        val f = flags()
        f.setTaskTokenBudget(TokenBudgetLimits.MIN)
        assertEquals(TokenBudgetLimits.MIN, f.taskTokenBudget())
        f.setTaskTokenBudget(TokenBudgetLimits.MAX)
        assertEquals(TokenBudgetLimits.MAX, f.taskTokenBudget())
        for (invalid in listOf(-1L, 0L, TokenBudgetLimits.MIN - 1, TokenBudgetLimits.MAX + 1)) {
            f.setTaskTokenBudget(invalid)
            assertNull("非法值按不限制处理: $invalid", f.taskTokenBudget())
        }
    }

    @Test fun toolReductionsCannotWidenOrRemoveTheLatestOwnerLimit() {
        val f = flags()
        assertEquals(LimitChange.Updated, f.setTaskTokenBudget(500_000, onlyReduce = true))
        assertEquals(LimitChange.Unchanged, f.setTaskTokenBudget(500_000, onlyReduce = true))
        assertEquals(LimitChange.RequiresUser, f.setTaskTokenBudget(null, onlyReduce = true))
        assertEquals(LimitChange.RequiresUser, f.setTaskTokenBudget(1_000_000, onlyReduce = true))
        assertEquals(500_000L, f.taskTokenBudget())

        f.setTaskTokenBudget(250_000)
        assertEquals(LimitChange.RequiresUser, f.setTaskTokenBudget(400_000, onlyReduce = true))
        assertEquals(LimitChange.Updated, f.setTaskTokenBudget(200_000, onlyReduce = true))
        assertEquals(200_000L, f.taskTokenBudget())
    }

    @Test fun proactiveDailyBudgetDefaultsTo200kAndNeverBecomesUnlimited() {
        val f = flags()
        assertEquals(200_000L, f.proactiveDailyTokenBudget())
        f.setProactiveDailyTokenBudget(50_000)
        assertEquals(50_000L, f.proactiveDailyTokenBudget())
        f.setProactiveDailyTokenBudget(null)
        assertEquals(200_000L, f.proactiveDailyTokenBudget())
        f.setProactiveDailyTokenBudget(TokenBudgetLimits.MIN)
        assertEquals(TokenBudgetLimits.MIN, f.proactiveDailyTokenBudget())
        for (invalid in listOf(-1L, 0L, TokenBudgetLimits.MIN - 1, TokenBudgetLimits.MAX + 1)) {
            f.setProactiveDailyTokenBudget(invalid)
            assertEquals("非法值按默认值处理: $invalid", 200_000L, f.proactiveDailyTokenBudget())
        }
    }
}
