package com.mechacorta.app

import ActionType
import CardType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/* Juega partidas completas respondiendo al azar como lo haría una persona. */
class GameSessionTest {
    private val modelos = File("../../modelos")
    private val asked = sortedMapOf<String, Int>()

    private fun randomMove(s: Snapshot, rnd: Random): Move {
        val t = s.targets
        val moves = mutableListOf(Move(ActionType.DRAW))
        for ((c, n) in s.hand) when {
            c == CardType.FAVOR -> t.forEach { moves.add(Move(ActionType.PLAY_CARD, c, seat = it.seat)) }
            c.isCat -> t.forEach {
                if (n >= 2) moves.add(Move(ActionType.PLAY_KITTENS, kittens = List(2) { c }, seat = it.seat))
                if (n >= 3) moves.add(Move(ActionType.PLAY_KITTENS, CardType.DEFUSE, List(3) { c }, it.seat))
            }
            c != CardType.DEFUSE && c != CardType.NOPE -> moves.add(Move(ActionType.PLAY_CARD, c))
        }
        if (s.fiveDifferent) moves.add(Move(ActionType.PLAY_KITTENS, kittens = Snapshot.CATS))
        return moves.random(rnd)
    }

    private fun playOne(rivals: List<Rival>, rnd: Random): Boolean {
        val done = CountDownLatch(1)
        var won = false
        var failure: Throwable? = null
        val lines = mutableListOf<String>()
        lateinit var session: GameSession
        session = GameSession(rivals, { modelos.resolve(it).readBytes() }, object : SessionUi {
            override fun update(state: Snapshot, line: String?) {
                line?.let { lines.add(it) }
                assertEquals(rivals.size, state.rivals.size)
            }
            override fun ask(ask: Ask, state: Snapshot) {
                val value: Any = when (ask) {
                    is Ask.Act -> randomMove(state, rnd)
                    is Ask.Veto -> rnd.nextBoolean()
                    is Ask.Give -> ask.cards.random(rnd)
                    is Ask.Take -> ask.cards.random(rnd)
                    is Ask.Hide -> rnd.nextInt(ask.deck + 1)
                    is Ask.Future -> Unit
                }
                val kind = if (ask is Ask.Act) "Act x" + ((value as Move).kittens?.size ?: 1) else ask.javaClass.simpleName
                asked.merge(kind, 1, Int::plus)
                assertTrue(session.answer(ask, value))
                assertTrue("una segunda respuesta debe ignorarse", !session.answer(ask, value))
            }
            override fun end(w: Boolean, winner: String) { won = w; done.countDown() }
            override fun error(t: Throwable) { failure = t; done.countDown() }
        }, delayMs = 0)
        session.start()
        assertTrue("partida bloqueada", done.await(20, TimeUnit.SECONDS))
        failure?.let { throw it }
        // Nadie ve qué carta roba un rival
        assertTrue(lines.none { it.contains(" roba ") && !it.endsWith("roba una carta") })
        return won
    }

    @Test fun partidasCompletasConTodosLosRivales() {
        val rnd = Random(1)
        var wins = 0
        val n = 400
        repeat(n) { i ->
            val rivals = List(1 + i % 4) { Rival.entries[(i + it * 3) % Rival.entries.size] }
            if (playOne(rivals, rnd)) wins++
        }
        println("Partidas: $n, ganadas al azar: $wins, preguntas: $asked")
        assertTrue(asked.keys.containsAll(listOf("Act x1", "Act x2", "Act x3", "Act x5", "Future", "Give", "Hide", "Take", "Veto")))
    }

    @Test fun lasJugadasImposiblesSeRechazan() {
        // La primera respuesta es ilegal: la sesión debe volver a preguntar, no aplicarla
        val again = CountDownLatch(1)
        var first = true
        lateinit var session: GameSession
        session = GameSession(listOf(Rival.NOVATO), { ByteArray(0) }, object : SessionUi {
            override fun update(state: Snapshot, line: String?) {}
            override fun ask(ask: Ask, state: Snapshot) {
                if (ask !is Ask.Act) return
                if (first) { first = false; session.answer(ask, Move(ActionType.PLAY_CARD, CardType.DEFUSE)) }
                else again.countDown()
            }
            override fun end(won: Boolean, winner: String) {}
            override fun error(t: Throwable) {}
        }, delayMs = 0)
        session.start()
        assertTrue(again.await(5, TimeUnit.SECONDS))
        session.stop()
    }
}
