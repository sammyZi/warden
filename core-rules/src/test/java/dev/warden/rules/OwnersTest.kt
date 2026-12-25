package dev.warden.rules

import org.junit.Assert.assertEquals
import org.junit.Test

class OwnersTest {
    /** Relinks as if exactly [installed] (UID to its packages) were on the phone. */
    private fun relink(owners: Map<Int, Set<String>>, vararg installed: Pair<Int, Set<String>>) = relink(
        owners,
        { uid -> installed.toMap()[uid].orEmpty() },
        { pkg -> installed.firstOrNull { pkg in it.second }?.first },
    )

    private val tor = setOf("tor.app")
    private val game = setOf("game")

    @Test fun nothingChanged() {
        assertEquals(mapOf(10_001 to tor) to emptyMap<Int, Int>(), relink(mapOf(10_001 to tor), 10_001 to tor))
    }

    @Test fun reinstalledAppKeepsItsSettings() {
        assertEquals(mapOf(10_009 to tor) to mapOf(10_001 to 10_009), relink(mapOf(10_001 to tor), 10_009 to tor))
    }

    @Test fun strangerWithAReusedUidInheritsNothing() {
        assertEquals(mapOf(-2 to tor) to mapOf(10_001 to -2), relink(mapOf(10_001 to tor), 10_001 to game))
    }

    @Test fun removedAppIsParkedUntilItsBack() {
        val (parked, moves) = relink(mapOf(10_001 to tor, 10_002 to game), 10_002 to game)
        assertEquals(mapOf(10_001 to -2), moves)
        assertEquals(parked to emptyMap<Int, Int>(), relink(parked, 10_002 to game)) // still gone: stays put
        assertEquals(
            mapOf(10_007 to tor, 10_002 to game) to mapOf(-2 to 10_007),
            relink(parked, 10_002 to game, 10_007 to tor),
        )
    }

    @Test fun parkedAppsNeverShareAKey() {
        val (next, _) = relink(mapOf(-2 to setOf("old"), 10_001 to tor, 10_002 to game))
        assertEquals(mapOf(-2 to setOf("old"), -3 to tor, -4 to game), next)
    }

    @Test fun sharedUidStaysWhileAnyOfItsAppsIsThere() {
        val both = setOf("a", "b")
        // "b" joined after the setting was made, then "a" left: the setting still covers "b".
        val (joined, _) = relink(mapOf(10_001 to setOf("a")), 10_001 to both)
        assertEquals(mapOf(10_001 to both) to emptyMap<Int, Int>(), relink(joined, 10_001 to setOf("b")))
        assertEquals(mapOf(10_005 to both) to mapOf(10_001 to 10_005), relink(joined, 10_005 to setOf("b")))
    }

    @Test fun twoAppsTradeUids() {
        val (next, moves) = relink(mapOf(10_001 to tor, 10_002 to game), 10_001 to game, 10_002 to tor)
        assertEquals(mapOf(10_001 to game, 10_002 to tor), next)
        assertEquals(
            mapOf(10_001 to Route.Vpn, 10_002 to Route.Tor),
            mapOf(10_001 to Route.Tor, 10_002 to Route.Vpn).rekeyed { moves[it] ?: it },
        )
    }

    @Test fun oldSettingWithNoKnownOwnerIsParkedNotGuessed() {
        assertEquals(mapOf(-2 to emptySet<String>()) to mapOf(10_001 to -2), relink(mapOf(10_001 to emptySet()), 10_009 to tor))
    }

    @Test fun androidNotAnsweringMovesNothing() {
        assertEquals(mapOf(10_001 to tor) to emptyMap<Int, Int>(), relink(mapOf(10_001 to tor), { null }, { null }))
    }

    @Test fun settingAlreadyMadeUnderTheNewUidWins() {
        assertEquals(mapOf(5 to "new"), mapOf(-2 to "old", 5 to "new").rekeyed { if (it == -2) 5 else it })
    }

    @Test fun parkedAppsDontCountAsUsingARoute() {
        val routes = mapOf(-2 to Route.Tor, -1 to Route.Vpn, 10_001 to Route.Vpn)
        assertEquals(emptySet<Int>(), routes.appsOn(Route.Tor))
        assertEquals(setOf(-1, 10_001), routes.appsOn(Route.Vpn))
    }
}
