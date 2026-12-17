package io.github.focusdpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneAccessTest {
    @Test fun fiveSearchesPerDayAndNoExtension() {
        var balance = Balance(10, 0, 0)
        repeat(5) {
            val start = balance.availableAt
            balance = requireNotNull(balance.spend(Access.INTERNET, start))
            assertEquals(start + 25 * 60_000L, balance.availableAt)
            assertNull(balance.spend(Access.INTERNET, balance.availableAt - 1))
        }
        assertNull(balance.spend(Access.INTERNET, balance.availableAt))
        assertEquals(5, balance.today(9).used)
        assertEquals(0, balance.today(11).used)
    }

    @Test fun earlyCloseDoesNotRefundOrRestartCooldown() {
        val opened = requireNotNull(Balance(1, 0, 0).spend(Access.INTERNET, 0))
        val closed = opened.end(1000)
        assertEquals(901_000L, closed.availableAt)
        assertEquals(1, closed.used)
        assertEquals(closed, closed.end(2000))
        assertNull(closed.today(2).spend(Access.INTERNET, 900_999))
        assertEquals(1, closed.today(2).spend(Access.INTERNET, 901_000)?.used)
    }

    @Test fun updateCanOnlyBeUsedOnceAndResetsAtMidnight() {
        val used = requireNotNull(Balance(7, 0, 0).spend(Access.UPDATE, 0))
        assertNull(used.end(1).spend(Access.UPDATE, PHONE_WINDOW))
        assertEquals(1, used.today(8).spend(Access.UPDATE, PHONE_WINDOW)?.used)
    }

    @Test fun updateStartsANewCooldownWithoutSpendingSearches() {
        val searches = Balance(1, 3, 120_000)
        assertNull(searches.spend(Access.INTERNET, 60_000))
        val after = searches.afterUpdate(60_000)
        assertEquals(3, after.used)
        assertNull(after.spend(Access.INTERNET, 959_999))
        assertEquals(4, after.spend(Access.INTERNET, 960_000)?.used)
    }
}
