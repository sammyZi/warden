package dev.warden.rules

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnersTest {
    private val tor = setOf("tor.app")
    private val game = setOf("game")
    private val nothing = emptyMap<Int, Int>()

    /** A phone with one rule map, relinked after every change like [Owners] does. */
    private inner class Phone {
        var owners = emptyMap<Int, Set<String>>()
        var blocked = emptyMap<Int, Boolean>()

        fun apps(vararg installed: Pair<Int, Set<String>>) {
            val orphans = blocked.keys.filter { it !in owners && it !in installed.toMap() }.associateWith { emptySet<String>() }
            val (next, moves) = relink(orphans + owners, installed.toMap())
            blocked = blocked.rekeyed { moves[it] ?: it }
            owners = next
        }
    }

    @Test fun blockSurvivesAReinstall() = with(Phone()) {
        apps(10_001 to tor, 10_002 to game)
        blocked = mapOf(10_001 to true)
        apps(10_002 to game)
        assertEquals("a removed app is still known", tor, owners[10_001])
        apps(10_002 to game, 10_009 to tor)
        assertEquals(mapOf(10_009 to true), blocked)
    }

    /** What went wrong on a real phone: the block came back as "Unknown" and the app was online. */
    @Test fun blockSetOnTheOpenPageOfARemovedAppIsStillThatApps() = with(Phone()) {
        apps(10_881 to tor)
        apps(10_002 to game)
        blocked = mapOf(10_881 to true)
        apps(10_002 to game, 10_882 to tor)
        assertEquals(mapOf(10_882 to true), blocked)
        assertEquals(tor, owners[10_882])
    }

    @Test fun strangerWithAReusedUidInheritsNothing() = with(Phone()) {
        apps(10_001 to tor)
        blocked = mapOf(10_001 to true)
        apps()
        apps(10_001 to game)
        assertEquals(mapOf(-2 to true), blocked)
        assertEquals(mapOf(-2 to tor, 10_001 to game), owners)
        apps(10_001 to game, 10_002 to tor) // and it's back
        assertEquals(mapOf(10_002 to true), blocked)
        assertEquals(mapOf(10_001 to game, 10_002 to tor), owners)
    }

    @Test fun removedAppsUidGoesToAnAppThatMovesThere() = with(Phone()) {
        apps(10_001 to tor, 10_002 to game)
        blocked = mapOf(10_001 to true, 10_002 to false)
        apps()
        apps(10_002 to tor)
        assertEquals(mapOf(10_002 to true, -2 to false), blocked)
    }

    @Test fun nothingChanged() {
        assertEquals(mapOf(10_001 to tor) to nothing, relink(mapOf(10_001 to tor), mapOf(10_001 to tor)))
    }

    @Test fun parkedAppsNeverShareAKey() {
        val owners = mapOf(-2 to setOf("old"), 10_001 to tor, 10_002 to game)
        val (_, moves) = relink(owners, mapOf(10_001 to setOf("x"), 10_002 to setOf("y")))
        assertEquals(mapOf(10_001 to -3, 10_002 to -4), moves)
    }

    @Test fun sharedUidStaysWhileAnyOfItsAppsIsThere() {
        val both = setOf("a", "b")
        // "b" joined after the setting was made, then "a" left: the setting still covers "b".
        val (joined, _) = relink(mapOf(10_001 to setOf("a")), mapOf(10_001 to both))
        assertEquals(mapOf(10_001 to both) to nothing, relink(joined, mapOf(10_001 to setOf("b"))))
        assertEquals(mapOf(10_005 to both) to mapOf(10_001 to 10_005), relink(joined, mapOf(10_005 to setOf("b"))))
    }

    @Test fun twoAppsTradeUids() {
        val (next, moves) = relink(mapOf(10_001 to tor, 10_002 to game), mapOf(10_001 to game, 10_002 to tor))
        assertEquals(mapOf(10_001 to game, 10_002 to tor), next)
        assertEquals(
            mapOf(10_001 to Route.Vpn, 10_002 to Route.Tor),
            mapOf(10_001 to Route.Tor, 10_002 to Route.Vpn).rekeyed { moves[it] ?: it },
        )
    }

    @Test fun oldSettingWithNoKnownOwnerIsNeverGuessed() = with(Phone()) {
        blocked = mapOf(10_001 to true)
        apps(10_009 to tor)
        assertEquals(mapOf(10_001 to true), blocked)
        apps(10_009 to tor, 10_001 to game)
        assertEquals(mapOf(-2 to true), blocked)
    }

    @Test fun settingAlreadyMadeUnderTheNewUidWins() {
        assertEquals(mapOf(5 to "new"), mapOf(-2 to "old", 5 to "new").rekeyed { if (it == -2) 5 else it })
    }

    @Test fun parkedAppsDontCountAsUsingARoute() {
        val routes = mapOf(-2 to Route.Tor, -1 to Route.Vpn, 10_001 to Route.Vpn)
        assertEquals(emptySet<Int>(), routes.appsOn(Route.Tor))
        assertEquals(setOf(-1, 10_001), routes.appsOn(Route.Vpn))
        assertTrue(Owners.gone(-2))
        assertFalse(Owners.gone(-1))
    }
}
