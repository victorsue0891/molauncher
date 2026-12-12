// molauncher contributors: added or modified for the reading dashboard, 2026-12-03. SPDX-License-Identifier: Apache-2.0
package com.saranomy.nolauncher

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class WeatherRulesTest {
    private val city = WeatherCity.TAIPEI
    private val now = Instant.parse("2026-12-03T05:00:00Z").toEpochMilli()
    private fun data() = WeatherForecast(city.key, city.today(now), 22.4, 17.2, 28.9, 45, now)

    @Test fun sameDayFreshCacheDoesNotFetchButExpiredDoes() {
        assertFalse(WeatherRules.shouldFetch(data(), city, now + 1000, 0, false))
        assertTrue(WeatherRules.shouldFetch(data(), city, now + WeatherRules.CACHE_MS, 0, false))
    }
    @Test fun yesterdayAndOtherCityAreNeverShownAsToday() {
        assertFalse(WeatherRules.usable(data().copy(date = city.today(now).minusDays(1)), city, now))
        assertFalse(WeatherRules.usable(data(), WeatherCity.QUICK[1], now))
        assertTrue(WeatherRules.shouldFetch(data().copy(date = city.today(now).minusDays(1)), city, now, 0, false))
    }
    @Test fun cityTimezoneDefinesTheDay() {
        val la = WeatherCity("Los Angeles", 34.05, -118.24, "America/Los_Angeles")
        assertEquals("2026-12-02", la.today(now).toString())
        assertEquals("2026-12-03", city.today(now).toString())
    }
    @Test fun failureBackoffAndManualRefreshDoNotHammerNetwork() {
        assertFalse(WeatherRules.shouldFetch(null, city, now, now - 1000, false))
        assertFalse(WeatherRules.shouldFetch(null, city, now, now - 1000, true))
        assertTrue(WeatherRules.shouldFetch(data(), city, now, now - 10000, true))
        assertTrue(WeatherRules.shouldFetch(null, city, now, now - 900000, false))
    }
    @Test fun invalidValuesAndClockRollbackInvalidateCache() {
        assertTrue(WeatherRules.usable(data().copy(temp = 16.5), city, now))
        assertFalse(WeatherRules.usable(data().copy(temp = Double.NaN), city, now))
        assertFalse(WeatherRules.usable(data().copy(low = Double.NaN), city, now))
        assertFalse(WeatherRules.usable(data().copy(low = 30.0), city, now))
        assertTrue(WeatherRules.shouldFetch(data(), city, now - 1000, now, false))
    }
    @Test fun codesIncludeFogFreezingRainThunderAndUnknown() {
        assertEquals(WeatherKind.FOG, WeatherRules.kind(45))
        assertEquals(WeatherKind.FREEZING_RAIN, WeatherRules.kind(67))
        assertEquals(WeatherKind.THUNDER, WeatherRules.kind(97))
        assertEquals(WeatherKind.UNKNOWN, WeatherRules.kind(-1))
    }
}
