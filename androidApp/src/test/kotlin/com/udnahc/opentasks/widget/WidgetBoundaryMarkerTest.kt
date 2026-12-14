package com.udnahc.opentasks.widget

import androidx.datastore.preferences.core.mutablePreferencesOf
import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.LOCAL_CACHE_OWNER_ID
import com.udnahc.opentasks.widget.WidgetBoundaryMarker.ifCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WidgetBoundaryMarkerTest {
    @Test
    fun refreshAndNavigationKeepTheRenderedOwnerThroughCallbackDelivery() {
        val params = WidgetBoundaryMarker.actionParameters("account-a", 7L)
        val origin = assertNotNull(WidgetBoundaryMarker.actionOrigin(params))
        assertTrue(WidgetBoundaryMarker.matches(origin, boundary("account-a", 7L)))
        assertFalse(WidgetBoundaryMarker.matches(origin, boundary("account-b", 7L)))
        assertFalse(WidgetBoundaryMarker.matches(origin, boundary("account-a", 8L)))
        assertNull(WidgetBoundaryMarker.actionOrigin(WidgetBoundaryMarker.actionParameters(null, 0L)))
    }


    @Test
    fun writeAndClearPersistAndRemoveBothBoundaryFields() {
        val preferences = mutablePreferencesOf()
        val boundary = boundary("account-a", 4L)

        WidgetBoundaryMarker.write(preferences, boundary)

        assertEquals("account-a", preferences[WidgetBoundaryMarker.ACCOUNT_ID_KEY])
        assertEquals(4L, preferences[WidgetBoundaryMarker.BOUNDARY_EPOCH_KEY])
        assertEquals(
            WidgetBoundaryMarker.Value("account-a", 4L),
            WidgetBoundaryMarker.read(preferences),
        )

        WidgetBoundaryMarker.clear(preferences)

        assertNull(preferences[WidgetBoundaryMarker.ACCOUNT_ID_KEY])
        assertNull(preferences[WidgetBoundaryMarker.BOUNDARY_EPOCH_KEY])
        assertFalse(WidgetBoundaryMarker.matches(preferences, boundary))
    }

    @Test
    fun transitionLogoutAndReauthenticationClearRejectThePreviousBoundary() {
        val boundary = boundary("account-a", 7L)

        listOf("transition", "logout", "reauthentication").forEach {
            val preferences = mutablePreferencesOf()
            WidgetBoundaryMarker.write(preferences, boundary)
            assertTrue(WidgetBoundaryMarker.matches(preferences, boundary))

            WidgetBoundaryMarker.clear(preferences)

            assertFalse(WidgetBoundaryMarker.matches(preferences, boundary))
        }
    }

    @Test
    fun blankBetweenAccountsRejectsLateAccountAAndAcceptsAccountB() {
        val accountA = boundary("account-a", 1L)
        val accountB = boundary("account-b", 2L)
        val preferences = mutablePreferencesOf()

        WidgetBoundaryMarker.write(preferences, accountA)
        assertTrue(WidgetBoundaryMarker.matches(preferences, accountA))

        WidgetBoundaryMarker.clear(preferences)
        assertFalse(WidgetBoundaryMarker.matches(preferences, accountA))
        assertFalse(WidgetBoundaryMarker.matches(preferences, accountB))

        WidgetBoundaryMarker.write(preferences, accountB)
        assertFalse(WidgetBoundaryMarker.matches(preferences, accountA))
        assertTrue(WidgetBoundaryMarker.matches(preferences, accountB))
    }

    @Test
    fun missingOrMalformedFilterOriginIsRejected() {
        assertNull(WidgetBoundaryMarker.filterOrigin(null, 0L))
        assertNull(WidgetBoundaryMarker.filterOrigin(null, 7L))
        assertNull(WidgetBoundaryMarker.filterOrigin(" ", 7L))
        assertNull(WidgetBoundaryMarker.filterOrigin("account-a", 0L))
        assertNull(WidgetBoundaryMarker.filterOrigin("account-a", -1L))
    }

    @Test
    fun filterSelectionRunsForItsRenderedOwnerIncludingLocalMode() {
        val local = boundary(LOCAL_CACHE_OWNER_ID, 7L).copy(
            canonicalEndpoint = "",
            serverInstanceId = "",
            capabilityVersion = 0,
            mode = CacheMode.LOCAL_ONLY,
        )
        for (current in listOf(boundary("account-a", 7L), local)) {
            val origin = assertNotNull(WidgetBoundaryMarker.filterOrigin(current.accountId, current.boundaryEpoch))
            val effects = mutableListOf<String>()
            origin.ifCurrent(current) {
                effects += "save"
                effects += "refresh"
            }
            assertEquals(listOf("save", "refresh"), effects)
        }
    }

    @Test
    fun loadedPickerRejectsResumeOrSaveAfterOwnerOrEpochChanges() {
        val origin = assertNotNull(WidgetBoundaryMarker.filterOrigin("account-a", 7L))
        val category = origin.ifCurrent(boundary("account-a", 7L)) { "A's category" }
        assertEquals("A's category", category)

        for (changed in listOf(null, boundary("account-b", 7L), boundary("account-a", 8L))) {
            assertNull(origin.ifCurrent(changed) { error("Stale category read or preference write") })
            if (changed != null) assertFalse(WidgetBoundaryMarker.matches(origin, changed))
        }
    }

    private fun boundary(accountId: String, boundaryEpoch: Long) = AccountBoundary(
        canonicalEndpoint = "https://tasks.example.com",
        serverInstanceId = "server",
        accountId = accountId,
        capabilityVersion = 2,
        boundaryEpoch = boundaryEpoch,
    )
}
