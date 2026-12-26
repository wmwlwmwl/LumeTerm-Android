package com.wmwlwmwl.lumeterm

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeSearchTest {
    @Test
    fun showsNoResultsOnlyWhenSearchingExistingServers() {
        assertTrue(homeSearchHasNoResults("prod", totalConnections = 3, visibleGroups = 0))
        assertFalse(homeSearchHasNoResults("", totalConnections = 3, visibleGroups = 0))
        assertFalse(homeSearchHasNoResults("prod", totalConnections = 0, visibleGroups = 0))
        assertFalse(homeSearchHasNoResults("prod", totalConnections = 3, visibleGroups = 1))
    }
}
