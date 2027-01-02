package com.mechacorta.app

import Action
import ActionType
import AggressiveBot
import AllwaysDrawBot
import CardType
import DefensiveBot
import EventType
import Game
import GameConfig
import GameEvent
import MlpPolicy
import Player
import PlayerSpec
import RLPlayer
import RandomBot
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/*
 * Une el motor (raíz del repositorio) con la interfaz. No usa nada de Android.
 *
 * El motor corre en su propio hilo. Cuando le toca decidir al humano, UiPlayer envía una pregunta
 * (Ask) a la interfaz y el hilo se queda esperando a que llegue la respuesta con answer().
 * La interfaz solo recibe copias (Snapshot): nunca ve las cartas de los rivales.
 */

// ---------------------------------------------------------------- Rivales

enum class Rival(val label: String, val short: String, val model: String? = null) {
    PPO("Red PPO (la más fuerte)", "PPO", "ppo_kittens.bin"),
    DQN("Red DQN", "DQN", "dqn_kittens.bin"),
    DQN2("Red DQN v2 (a medio entrenar)", "DQN v2", "dqn_v2.bin"),
    AGRESIVO("Bot agresivo", "Agresivo"),
    PRUDENTE("Bot prudente", "Prudente"),
    AZAR("Bot al azar", "Azar"),
    NOVATO("Bot que solo roba", "Novato");
}

// ---------------------------------------------------------------- Mensajes

class RivalView(val seat: Int, val name: String, val alive: Boolean, val cards: Int, val current: Boolean)

class Snapshot(
    val hand: List<Pair<CardType, Int>>,
    val rivals: List<RivalView>,      // en orden de juego a partir de mí
    val deck: Int,
    val bombs: Int,
    val discard: List<CardType>,
    val myTurn: Boolean,
    val turnsLeft: Int,
    val alive: Boolean,
) {
    fun count(c: CardType) = hand.firstOrNull { it.first == c }?.second ?: 0
    val targets get() = rivals.filter { it.alive && it.cards > 0 }
    val fiveDifferent get() = CATS.all { count(it) > 0 }

    companion object { val CATS = CardType.entries.filter { it.isCat } }
}

sealed class Ask {
    class Act : Ask()                                                    // responde Move
    class Veto(val text: String, val cancelled: Boolean) : Ask()         // responde Boolean
    class Give(val to: String, val cards: List<CardType>) : Ask()        // responde CardType
    class Take(val cards: List<CardType>) : Ask()                        // responde CardType
    class Hide(val deck: Int) : Ask()                                    // responde Int
    class Future(val cards: List<CardType>) : Ask()                      // responde cualquier cosa
}

class Move(
    val type: ActionType,
    val card: CardType? = null,
    val kittens: List<CardType>? = null,
    val seat: Int? = null,
)

// Se llama siempre desde el hilo de la partida
interface SessionUi {
    fun update(state: Snapshot, line: String?)
    fun ask(ask: Ask, state: Snapshot)
    fun end(won: Boolean, winner: String)
    fun error(t: Throwable)
}

// ---------------------------------------------------------------- Partida

class GameSession(
    private val rivals: List<Rival>,
    private val loadModel: (String) -> ByteArray,
    private val ui: SessionUi,
    private val delayMs: Long = 750,
) {
    private val answers = LinkedBlockingQueue<Any>()
    @Volatile private var pending: Ask? = null
    private lateinit var game: Game
    private lateinit var me: UiPlayer
    private var worker: Thread? = null

    fun start() {
        worker = thread(name = "partida") {
            try {
                val winner = create().run()
                ui.end(winner === me, winner.name)
            } catch (e: InterruptedException) {
                // stop(): se abandona la partida
            } catch (t: Throwable) {
                ui.error(t)
            }
        }
    }

    fun stop() { worker?.interrupt() }

    // Ignora respuestas repetidas o de una pregunta anterior (dobles toques)
    @Synchronized
    fun answer(ask: Ask, value: Any): Boolean {
        if (pending !== ask) return false
        pending = null
        answers.add(value)
        return true
    }

    private fun create(): Game {
        val specs = mutableListOf(PlayerSpec("me", "Tú"))
        rivals.forEachIndexed { i, r ->
            val repeated = rivals.count { it == r } > 1
            val number = rivals.take(i + 1).count { it == r }
            specs.add(PlayerSpec(r.name, if (repeated) "${r.short} $number" else r.short))
        }
        specs.shuffle()
        val config = GameConfig(specs)
        config.verbose = false
        config.delay = 0

        val policies = HashMap<String, MlpPolicy>()
        game = Game(config, onEvent = ::onEvent) { spec ->
            if (spec.type == "me") UiPlayer(spec.name).also { me = it }
            else when (val r = Rival.valueOf(spec.type)) {
                Rival.AGRESIVO -> AggressiveBot(spec.name)
                Rival.PRUDENTE -> DefensiveBot(spec.name)
                Rival.AZAR -> RandomBot(spec.name)
                Rival.NOVATO -> AllwaysDrawBot(spec.name)
                else -> RLPlayer(spec.name, policies.getOrPut(r.model!!) { MlpPolicy(loadModel(r.model)) }::decide)
            }
        }
        return game
    }

    private fun snapshot(): Snapshot {
        val players = game.getPlayers()
        val mine = players.indexOf(me)
        val current = game.getCurrentPlayer()
        return Snapshot(
            hand = CardType.entries.mapNotNull { c -> me.count(c).takeIf { it > 0 }?.let { c to it } },
            rivals = (1 until players.size).map { k ->
                val seat = (mine + k) % players.size
                val p = players[seat]
                RivalView(seat, p.name, p.alive, p.hand.size, p === current)
            },
            deck = game.getDeckSize(),
            bombs = game.getAlivePlayersSize() - 1,
            discard = game.getDiscardPile().toList(),
            myTurn = current === me,
            turnsLeft = game.getTurnsLeft(),
            alive = me.alive,
        )
    }

    // ------------------------------------------------ Registro de jugadas

    private fun onEvent(e: GameEvent) {
        ui.update(snapshot(), describe(e))
        // Pausa para poder seguir lo que hacen los rivales (más corta si ya estoy eliminado)
        val quiet = e.type == EventType.TURN || e.type == EventType.WIN
        if (!quiet && delayMs > 0) Thread.sleep(if (!me.alive) delayMs / 3 else if (e.player === me) delayMs / 2 else delayMs)
    }

    private fun describe(e: GameEvent): String? {
        val mine = e.player === me
        val who = e.player.name
        val other = e.other?.let { if (it === me) "ti" else it.name }
        fun say(you: String, they: String) = if (mine) you else "$who $they"
        return when (e.type) {
            EventType.TURN -> null
            EventType.PLAY -> say("Juegas", "juega") + " " + describe(e.action!!)
            EventType.NOPE -> say("Juegas", "juega") + " ${CardType.NOPE.title}"
            EventType.CANCELLED -> "La jugada queda anulada"
            EventType.DRAW -> if (mine) "Robas ${e.card!!.title}" else "$who roba una carta"
            EventType.KITTEN -> say("¡Has robado una Bomba!", "ha robado una Bomba")
            EventType.DEFUSE -> say("La desactivas con tus Tijeras", "la desactiva con unas Tijeras")
            EventType.HIDDEN -> say("Escondes la Bomba en el mazo", "esconde la Bomba en el mazo")
            EventType.EXPLODE -> say("¡BUM! Has explotado", "explota. ¡BUM!")
            // Las cartas que cambian de mano solo las conocen los implicados (en un trío se pide en voz alta)
            EventType.TRANSFER -> {
                val known = mine || e.other === me || e.action?.kittens?.size == 3
                val what = if (known) e.card!!.title else "una carta"
                if (e.other === me) "$who se lleva tu carta $what"
                else say("Consigues $what de $other", "consigue $what de $other")
            }
            EventType.NOTHING -> say("No consigues nada de $other", "no consigue nada de $other")
            EventType.TAKE -> say("Recuperas", "recupera") + " ${e.card!!.title} de los descartes"
            EventType.WIN -> say("¡Has ganado!", "gana la partida")
        }
    }

    private fun describe(a: Action): String {
        val target = a.target?.let { if (it === me) "ti" else it.name }
        return when (a.kittens?.size) {
            null -> a.card!!.title + (target?.let { " a $it" } ?: "")
            2 -> "una pareja de ${a.kittens!![0].title} contra $target"
            3 -> "un trío de ${a.kittens!![0].title} contra $target y pide ${a.card!!.title}"
            else -> "cinco piezas distintas"
        }
    }

    // ------------------------------------------------ Jugador humano

    private inner class UiPlayer(name: String) : Player(name) {
        override val isHuman = true

        private fun ask(a: Ask): Any {
            answers.clear()
            pending = a
            ui.ask(a, snapshot())
            return answers.take()
        }

        override fun act(game: Game): Action {
            while (true) {
                val a = toAction(ask(Ask.Act()) as Move)
                if (a != null) return a   // el motor no valida las jugadas: se vuelve a preguntar
            }
        }

        private fun toAction(m: Move): Action? {
            val target = m.seat?.let { game.getPlayers().getOrNull(it) }
            val validTarget = target != null && target in game.getTargetsFor(this)
            val kittens = m.kittens
            val ok = when (m.type) {
                ActionType.DRAW -> return Action(this, ActionType.DRAW)
                ActionType.PLAY_CARD -> m.card != null && has(m.card) && when (m.card) {
                    CardType.FAVOR -> validTarget
                    CardType.ATTACK, CardType.SKIP, CardType.SHUFFLE, CardType.SEE_THE_FUTURE -> target == null
                    else -> false
                }
                ActionType.PLAY_KITTENS -> kittens != null && when (kittens.size) {
                    2 -> validTarget && m.card == null
                    3 -> validTarget && m.card != null && m.card != CardType.EXPLODING_KITTEN
                    5 -> m.card == null && target == null && kittens.toSet().size == 5
                    else -> false
                } && kittens.all { it.isCat } && (kittens.size == 5 || kittens.toSet().size == 1) &&
                    kittens.groupingBy { it }.eachCount().all { count(it.key) >= it.value }
            }
            return if (ok) Action(this, m.type, m.card, kittens, target) else null
        }

        override fun nopes(action: Action, alreadyNoped: Boolean): Boolean {
            val who = if (action.actor === this) "Has jugado" else "${action.actor.name} juega"
            return ask(Ask.Veto("$who ${describe(action)}", alreadyNoped)) as Boolean
        }

        override fun favor(action: Action): CardType {
            val cards = hand.distinct().sorted()
            return (ask(Ask.Give(action.actor.name, cards)) as CardType).also { check(it in cards) }
        }

        override fun chooseCard(discardPile: List<CardType>): CardType {
            val cards = discardPile.distinct().sorted()
            return (ask(Ask.Take(cards)) as CardType).also { check(it in cards) }
        }

        override fun explodingKittenPosition(game: Game): Int {
            val size = game.getDeckSize()
            return if (size == 0) 0 else (ask(Ask.Hide(size)) as Int).coerceIn(0, size)
        }

        override fun sawFuture(cards: List<CardType>) { ask(Ask.Future(cards)) }
    }
}
