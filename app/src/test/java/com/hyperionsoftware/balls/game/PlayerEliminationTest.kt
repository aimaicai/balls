package com.hyperionsoftware.balls.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// Once the player is out, the match carries on for them to watch (see GameRenderer's death
// sequence): the loss is reported once, with what knocked them out, and the bots keep playing.
class PlayerEliminationTest {

    @Test
    fun `being absorbed reports the loss once, names the absorber, and the bots play on`() {
        val listener = TestGameListener()
        val engine = GameEngine(botCount = 3, powerUpFrequencyLevel = 1, listener = listener)
        val player = engine.player
        val bots = engine.blobs.filter { it !== player }
        val killer = bots[0]
        killer.radius = 80f
        player.radius = 40f
        killer.position = Vector2(player.position.x + 50f, player.position.y)
        // The other bots well away, so nothing else happens to them meanwhile.
        bots[1].position = Vector2(300f, 300f)
        bots[2].position = Vector2(engine.safeZoneCenterX * 2f - 300f, 300f)

        engine.update(1f / 60f)

        assertTrue(!player.alive)
        assertEquals(DeathCause.ABSORBED, engine.playerDeathCause)
        assertEquals(killer.id, engine.playerKillerId)
        assertEquals(1, listener.gameOverCount)
        assertTrue(engine.isPlayerEliminated)

        val before = bots[1].position.copy()
        repeat(60) { engine.update(1f / 60f) }
        assertEquals("the loss is reported only once", 1, listener.gameOverCount)
        assertNotEquals("the bots keep moving", before, bots[1].position)
    }

    @Test
    fun `running out of air outside the zone is reported as a zone death with no killer`() {
        val listener = TestGameListener()
        val engine = GameEngine(botCount = 2, powerUpFrequencyLevel = 1, listener = listener)
        val player = engine.player
        player.position = Vector2(20f, 20f)
        player.radius = GameConfig.ZONE_DEATH_RADIUS + 0.01f
        // Shrink the zone out from under the player by running the clock until it's outside.
        repeat(60 * 30) { if (player.alive) engine.update(1f / 60f) }

        assertTrue(!player.alive)
        assertTrue(engine.playerDeathCause == DeathCause.ZONE || engine.playerDeathCause == DeathCause.DEFLATED)
        assertEquals(-1, engine.playerKillerId)
        assertEquals(1, listener.gameOverCount)
    }
}
