import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/*
 * ============================================================================
 *  Bridge.kt — Puente entre el motor de Exploding Kittens y Python (JPype)
 * ============================================================================
 *
 *  Cadena (todo en un mismo proceso):
 *
 *    MaskablePPO (Python) <-> KittensEnv (Python) <-> JPype <-> EnvBridge (Kotlin)
 *        <-> dos SynchronousQueue <-> RLPlayer (Kotlin, hilo del juego)
 *
 *  RLPlayer NO depende de las colas: recibe una función `decide(obs, mask) -> acción`.
 *  - Entrenando, `decide` manda el estado a Python y espera la respuesta (EnvBridge).
 *  - En la APK, `decide` ejecutará el modelo ONNX.
 *  Así la observación y la máscara se escriben una sola vez, aquí, en Kotlin.
 *
 *  Si cambias Acts o Obs hay que reentrenar y reexportar el modelo.
 */

// ---------------------------------------------------------------- Tipos de decisión

enum class Decision {
    ACT,          // acción principal del turno
    NOPE,         // responder (o no) con Nope a una acción
    FAVOR,        // qué carta entregar cuando te piden un Favor
    DISCARD,      // qué carta coger de los descartes (cinco gatos)
    EK_POSITION;  // dónde esconder el Exploding Kitten tras desactivarlo
}

// ---------------------------------------------------------------- Espacio de acciones

/*
 * Un único espacio discreto para todas las decisiones; la máscara deja activas solo
 * las acciones legales de la decisión actual.
 *
 * Los objetivos se indican por "rival relativo": 0 = el siguiente en el orden de juego,
 * 1 = el de después, etc. (hasta 4 rivales).
 */
object Acts {
    const val MAX_OPP = 4
    val CATS: List<CardType> = CardType.entries.filter { it.isCat }                         // 5
    val PICKABLE: List<CardType> = CardType.entries.filter { it != CardType.EXPLODING_KITTEN } // 12

    // --- ACT ---
    const val DRAW = 0
    const val SKIP = 1
    const val ATTACK = 2
    const val SHUFFLE = 3
    const val SEE_FUTURE = 4
    const val FAVOR = 5                                   // + rival           (4)
    val PAIR = FAVOR + MAX_OPP                            // + gato*4 + rival  (20)
    val TRIO = PAIR + CATS.size * MAX_OPP                 // + rival*12 + carta pedida (48)
    val FIVE = TRIO + MAX_OPP * PICKABLE.size             // cinco gatos distintos (1)
    // --- NOPE ---
    val NO_NOPE = FIVE + 1
    val NOPE = NO_NOPE + 1
    // --- FAVOR (carta a entregar) ---
    val GIVE = NOPE + 1                                   // + carta (12)
    // --- DISCARD (carta a coger) ---
    val TAKE = GIVE + PICKABLE.size                       // + carta (12)
    // --- EK_POSITION ---
    // profundidad 0..4 (0 = arriba del todo), 5 = fondo, 6 = posición aleatoria
    val EK_POS = TAKE + PICKABLE.size
    const val EK_DEPTHS = 5
    const val EK_SLOTS = EK_DEPTHS + 2

    val N = EK_POS + EK_SLOTS                             // 111

    fun name(a: Int): String = when {
        a == DRAW -> "draw"
        a == SKIP -> "skip"
        a == ATTACK -> "attack"
        a == SHUFFLE -> "shuffle"
        a == SEE_FUTURE -> "see_future"
        a in FAVOR until PAIR -> "favor(rival ${a - FAVOR})"
        a in PAIR until TRIO -> {
            val i = a - PAIR
            "pair(${CATS[i / MAX_OPP].label}, rival ${i % MAX_OPP})"
        }
        a in TRIO until FIVE -> {
            val i = a - TRIO
            "trio(rival ${i / PICKABLE.size}, pide ${PICKABLE[i % PICKABLE.size].label})"
        }
        a == FIVE -> "five_kittens"
        a == NO_NOPE -> "no_nope"
        a == NOPE -> "nope"
        a in GIVE until TAKE -> "give(${PICKABLE[a - GIVE].label})"
        a in TAKE until EK_POS -> "take(${PICKABLE[a - TAKE].label})"
        a in EK_POS until N -> when (val k = a - EK_POS) {
            EK_DEPTHS -> "ek_bottom"
            EK_DEPTHS + 1 -> "ek_random"
            else -> "ek_depth($k)"
        }
        else -> "invalid($a)"
    }
}

// ---------------------------------------------------------------- Observación

/*
 * Vector de tamaño fijo (Obs.SIZE) con valores aproximadamente en [0, 1].
 * Solo contiene información que un jugador real conocería.
 *
 *   [  0..  4] tipo de decisión (one-hot)
 *   [  5.. 17] mi mano: cantidad de cada CardType / 5
 *   [ 18.. 30] pila de descartes: cantidad de cada CardType / 5
 *   [ 31]      cartas en el mazo / 50
 *   [ 32]      prob. ingenua de gatito arriba = (vivos - 1) / mazo
 *   [ 33]      turnos pendientes del jugador en turno / 2
 *   [ 34]      ¿es mi turno?
 *   [ 35]      jugadores vivos / 5
 *   [ 36]      jugadores totales / 5
 *   [ 37.. 52] 4 rivales relativos x (existe, vivo, cartas en mano / 10, ¿está en turno?)
 *   [ 53.. 94] 3 primeras cartas del mazo que conozco x (13 CardType + desconocida)
 *   [ 95]      ¿conozco la posición de algún gatito?
 *   [ 96]      profundidad del gatito conocido más cercano / 10 (1 si no)
 *   --- contexto de NOPE / FAVOR (ceros en otras decisiones) ---
 *   [ 97..101] quién actúa: yo, rival 0..3 (one-hot)
 *   [102..117] qué acción: carta jugada (13) o 2/3/5 gatos (3)
 *   [118]      ¿el objetivo soy yo?
 *   [119]      ¿la acción ya está anulada?
 *   [120..132] carta pedida en un trío (one-hot CardType)
 */
object Obs {
    const val SIZE = 133
    const val FUTURE = 3
}

private class ObsWriter {
    val v = FloatArray(Obs.SIZE)
    var pos = 0
    fun put(x: Float) { v[pos++] = x }
    fun put(b: Boolean) = put(if (b) 1f else 0f)
    fun oneHot(i: Int, n: Int) { if (i in 0 until n) v[pos + i] = 1f; pos += n }
    fun skip(n: Int) { pos += n }
    fun done(): FloatArray { check(pos == Obs.SIZE) { "Obs: $pos != ${Obs.SIZE}" }; return v }
}

// ---------------------------------------------------------------- Jugador RL

class RLPlayer(
    name: String,
    private val decide: (FloatArray, BooleanArray) -> Int,
) : Player(name) {
    override val isHuman = false

    // Se asigna justo después de crear la partida
    lateinit var game: Game

    // Lo que sé del mazo: profundidad -> carta (0 = arriba del todo)
    private var known = HashMap<Int, CardType>()
    private var historySeen = 0

    // ------------------------------------------------ API de Player

    override fun onGameStart(game: Game) {
        this.game = game
        known = HashMap()
        historySeen = 0
    }

    override fun act(game: Game): Action {
        this.game = game
        sync()
        val opps = opponents()
        val mask = BooleanArray(Acts.N)

        mask[Acts.DRAW] = true
        mask[Acts.SKIP] = has(CardType.SKIP)
        mask[Acts.ATTACK] = has(CardType.ATTACK)
        mask[Acts.SHUFFLE] = has(CardType.SHUFFLE)
        mask[Acts.SEE_FUTURE] = has(CardType.SEE_THE_FUTURE) && game.getDeckSize() > 0

        val trioCat = trioCat()
        for (k in 0 until Acts.MAX_OPP) {
            if (!isTarget(opps[k])) continue
            mask[Acts.FAVOR + k] = has(CardType.FAVOR)
            Acts.CATS.forEachIndexed { c, cat ->
                mask[Acts.PAIR + c * Acts.MAX_OPP + k] = count(cat) >= 2
            }
            if (trioCat != null) {
                for (j in Acts.PICKABLE.indices) mask[Acts.TRIO + k * Acts.PICKABLE.size + j] = true
            }
        }
        mask[Acts.FIVE] = canPlayFiveKittens()

        val a = ask(Decision.ACT, mask)
        return when {
            a == Acts.DRAW -> Action(this, ActionType.DRAW)
            a == Acts.SKIP -> Action(this, ActionType.PLAY_CARD, CardType.SKIP)
            a == Acts.ATTACK -> Action(this, ActionType.PLAY_CARD, CardType.ATTACK)
            a == Acts.SHUFFLE -> Action(this, ActionType.PLAY_CARD, CardType.SHUFFLE)
            a == Acts.SEE_FUTURE -> Action(this, ActionType.PLAY_CARD, CardType.SEE_THE_FUTURE)
            a < Acts.PAIR -> Action(this, ActionType.PLAY_CARD, CardType.FAVOR, target = opps[a - Acts.FAVOR])
            a < Acts.TRIO -> {
                val i = a - Acts.PAIR
                val cat = Acts.CATS[i / Acts.MAX_OPP]
                Action(this, ActionType.PLAY_KITTENS, kittens = List(2) { cat }, target = opps[i % Acts.MAX_OPP])
            }
            a < Acts.FIVE -> {
                val i = a - Acts.TRIO
                Action(this, ActionType.PLAY_KITTENS,
                    card = Acts.PICKABLE[i % Acts.PICKABLE.size],
                    kittens = List(3) { trioCat!! },
                    target = opps[i / Acts.PICKABLE.size])
            }
            else -> Action(this, ActionType.PLAY_KITTENS, kittens = Acts.CATS)  // FIVE
        }
    }

    override fun nopes(action: Action, alreadyNoped: Boolean): Boolean {
        sync()
        val mask = BooleanArray(Acts.N)
        mask[Acts.NO_NOPE] = true
        mask[Acts.NOPE] = true
        return ask(Decision.NOPE, mask, action, alreadyNoped) == Acts.NOPE
    }

    override fun favor(action: Action): CardType {
        sync()
        val mask = BooleanArray(Acts.N)
        Acts.PICKABLE.forEachIndexed { j, c -> mask[Acts.GIVE + j] = has(c) }
        return Acts.PICKABLE[ask(Decision.FAVOR, mask, action) - Acts.GIVE]
    }

    override fun chooseCard(discardPile: List<CardType>): CardType {
        sync()
        val mask = BooleanArray(Acts.N)
        Acts.PICKABLE.forEachIndexed { j, c -> mask[Acts.TAKE + j] = c in discardPile }
        return Acts.PICKABLE[ask(Decision.DISCARD, mask) - Acts.TAKE]
    }

    override fun explodingKittenPosition(game: Game): Int {
        this.game = game
        sync()
        shiftDraw()   // el gatito que acabo de robar ya no está en el mazo

        val size = game.getDeckSize()
        val mask = BooleanArray(Acts.N)
        for (d in 0 until Acts.EK_DEPTHS) mask[Acts.EK_POS + d] = d <= size
        mask[Acts.EK_POS + Acts.EK_DEPTHS] = true       // fondo
        mask[Acts.EK_POS + Acts.EK_DEPTHS + 1] = true   // aleatoria

        val pos = when (val k = ask(Decision.EK_POSITION, mask) - Acts.EK_POS) {
            Acts.EK_DEPTHS -> size
            Acts.EK_DEPTHS + 1 -> Random.nextInt(0, size + 1)
            else -> k
        }
        insertKnown(pos, CardType.EXPLODING_KITTEN)
        return pos
    }

    override fun sawFuture(cards: List<CardType>) {
        sync()
        cards.forEachIndexed { i, c -> known[i] = c }
    }

    // ------------------------------------------------ Decisión

    private fun ask(
        decision: Decision,
        mask: BooleanArray,
        ctx: Action? = null,
        alreadyNoped: Boolean = false,
    ): Int {
        val a = decide(observe(decision, ctx, alreadyNoped), mask)
        require(a in mask.indices && mask[a]) { "Acción ilegal ${Acts.name(a)} ($a) en $decision" }
        return a
    }

    // ------------------------------------------------ Observación

    fun observe(decision: Decision, ctx: Action? = null, alreadyNoped: Boolean = false): FloatArray {
        val w = ObsWriter()
        val players = game.getPlayers()
        val opps = opponents()
        val deckSize = game.getDeckSize()
        val alive = game.getAlivePlayersSize()
        val current = game.getCurrentPlayer()

        w.oneHot(decision.ordinal, Decision.entries.size)
        CardType.entries.forEach { c -> w.put(count(c) / 5f) }
        val discard = game.getDiscardPile()
        CardType.entries.forEach { c -> w.put(discard.count { it == c } / 5f) }
        w.put(deckSize / 50f)
        w.put(if (deckSize > 0) ((alive - 1).toFloat() / deckSize).coerceAtMost(1f) else 0f)
        w.put(game.getTurnsLeft() / 2f)
        w.put(current === this)
        w.put(alive / 5f)
        w.put(players.size / 5f)

        for (k in 0 until Acts.MAX_OPP) {
            val p = opps[k]
            w.put(p != null)
            w.put(p?.alive == true)
            w.put((p?.hand?.size ?: 0) / 10f)
            w.put(p != null && p === current)
        }

        for (d in 0 until Obs.FUTURE) {
            val c = known[d]
            w.oneHot(c?.ordinal ?: CardType.entries.size, CardType.entries.size + 1)
        }

        val ek = known.filterValues { it == CardType.EXPLODING_KITTEN }.keys.minOrNull()
        w.put(ek != null)
        w.put(if (ek != null) (ek / 10f).coerceAtMost(1f) else 1f)

        if (ctx == null) {
            w.skip(5 + 16 + 1 + 1 + CardType.entries.size)
        } else {
            val actorSlot = if (ctx.actor === this) 0 else opps.indexOfFirst { it === ctx.actor } + 1
            w.oneHot(actorSlot, 5)
            val kind = when (ctx.kittens?.size) {
                null -> ctx.card?.ordinal ?: -1
                2 -> CardType.entries.size
                3 -> CardType.entries.size + 1
                else -> CardType.entries.size + 2
            }
            w.oneHot(kind, CardType.entries.size + 3)
            w.put(ctx.target === this)
            w.put(alreadyNoped)
            val requested = if (ctx.kittens?.size == 3) ctx.card?.ordinal ?: -1 else -1
            w.oneHot(requested, CardType.entries.size)
        }
        return w.done()
    }

    // ------------------------------------------------ Utilidades

    // Rivales en orden de juego a partir de mí (null si no hay tantos jugadores)
    private fun opponents(): List<Player?> {
        val players = game.getPlayers()
        val me = players.indexOfFirst { it === this }
        return List(Acts.MAX_OPP) { k ->
            if (k + 1 < players.size) players[(me + k + 1) % players.size] else null
        }
    }

    private fun isTarget(p: Player?) = p != null && p.alive && p.hand.isNotEmpty()

    // Gato que se usa en un trío: el que más copias tiene (si alguno llega a 3)
    private fun trioCat(): CardType? =
        Acts.CATS.filter { count(it) >= 3 }.maxByOrNull { count(it) }

    // Actualiza lo que sé del mazo con las acciones nuevas del historial
    private fun sync() {
        val history = game.getHistory()
        for (i in historySeen until history.size) {
            val r = history[i]
            val a = r.action
            when {
                a.type == ActionType.DRAW && r.defused ->
                    // Si fui yo ya lo apunté en explodingKittenPosition; si fue otro, no sé dónde lo puso
                    if (a.actor !== this) known.clear()
                a.type == ActionType.DRAW -> shiftDraw()
                a.type == ActionType.PLAY_CARD && a.card == CardType.SHUFFLE && !r.noped -> known.clear()
            }
        }
        historySeen = history.size
    }

    private fun shiftDraw() {
        known = HashMap(known.filterKeys { it > 0 }.mapKeys { it.key - 1 })
    }

    private fun insertKnown(pos: Int, card: CardType) {
        known = HashMap(known.mapKeys { if (it.key >= pos) it.key + 1 else it.key })
        known[pos] = card
    }
}

// ---------------------------------------------------------------- Mensaje hacia Python

class Step(
    @JvmField val obs: FloatArray,
    @JvmField val mask: BooleanArray,
    @JvmField val reward: Float,
    @JvmField val done: Boolean,
    @JvmField val decision: Int,       // Decision.ordinal (-1 si la partida acabó)
    @JvmField val error: String? = null,
)

// ---------------------------------------------------------------- Entorno para Python

/*
 * Uso desde Python (JPype):
 *   bridge = EnvBridge(["random", "defensive"])   # rivales por defecto
 *   s = bridge.reset()                            # o bridge.resetWith(["aggressive"])
 *   while not s.done: s = bridge.step(accion)     # accion debe cumplir s.mask
 *
 * Recompensa: +1 si el agente gana, -1 si pierde (solo al final).
 */
class EnvBridge(private val defaultRivals: Array<String>) {
    companion object {
        val VALID_RIVALS = setOf("defensive", "aggressive", "random", "alwaysdraw")
        const val TIMEOUT_S = 30L
    }

    private var out = SynchronousQueue<Step>()
    private var inp = SynchronousQueue<Int>()
    private var gameThread: Thread? = null
    private var lastMask: BooleanArray? = null

    init { validate(defaultRivals) }

    fun obsSize(): Int = Obs.SIZE
    fun nActions(): Int = Acts.N
    fun actionName(a: Int): String = Acts.name(a)
    fun decisionName(d: Int): String = Decision.entries.getOrNull(d)?.name ?: "END"

    fun reset(): Step = resetWith(defaultRivals)

    fun resetWith(rivals: Array<String>): Step {
        validate(rivals)
        while (true) {
            val s = startGame(rivals)
            // Raro: si la partida acaba antes de que el agente decida nada, se repite
            if (!s.done) return s
        }
    }

    fun step(action: Int): Step {
        val mask = lastMask ?: error("La partida ha terminado o no ha empezado: llama a reset()")
        require(action in mask.indices && mask[action]) { "Acción ilegal: ${Acts.name(action)} ($action)" }
        check(inp.offer(action, TIMEOUT_S, TimeUnit.SECONDS)) { "El juego no responde" }
        return receive()
    }

    // Detiene la partida en curso (si la hay)
    fun close() {
        gameThread?.let { it.interrupt(); it.join(1000) }
        gameThread = null
        lastMask = null
    }

    private fun startGame(rivals: Array<String>): Step {
        close()
        val o = SynchronousQueue<Step>()
        val i = SynchronousQueue<Int>()
        out = o
        inp = i

        val agent = RLPlayer("RL") { obs, mask ->
            // Las primeras posiciones de obs son el one-hot del tipo de decisión
            val decision = Decision.entries.indices.first { obs[it] == 1f }
            o.put(Step(obs, mask, 0f, false, decision))
            i.take()
        }

        val seat = Random.nextInt(rivals.size + 1)
        val types = rivals.toMutableList().apply { add(seat, "rl") }
        val config = GameConfig(types.mapIndexed { k, t -> PlayerSpec(t, if (t == "rl") "RL" else "P$k") }.toMutableList())
        config.verbose = false
        config.delay = 0

        val game = Game(config) { spec -> if (spec.type == "rl") agent else createPlayer(spec) }
        agent.game = game

        gameThread = thread(isDaemon = true, name = "kittens-game") {
            try {
                val winner = game.run()
                val reward = if (winner === agent) 1f else -1f
                o.put(Step(FloatArray(Obs.SIZE), BooleanArray(Acts.N) { true }, reward, true, -1))
            } catch (e: InterruptedException) {
                // reset()/close() mientras se jugaba: se abandona la partida
            } catch (t: Throwable) {
                try {
                    o.put(Step(FloatArray(Obs.SIZE), BooleanArray(Acts.N), 0f, true, -1, t.stackTraceToString()))
                } catch (e: InterruptedException) {}
            }
        }
        return receive()
    }

    private fun receive(): Step {
        val s = out.poll(TIMEOUT_S, TimeUnit.SECONDS) ?: error("El juego no responde")
        if (s.error != null) { lastMask = null; error("Error dentro del juego:\n${s.error}") }
        lastMask = if (s.done) null else s.mask
        return s
    }

    private fun validate(rivals: Array<String>) {
        require(rivals.size in 1..4) { "Hacen falta de 1 a 4 rivales (hay ${rivals.size})" }
        rivals.forEach { require(it in VALID_RIVALS) { "Tipo de rival no válido: '$it'. Válidos: $VALID_RIVALS" } }
    }
}
