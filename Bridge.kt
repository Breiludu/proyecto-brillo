import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Actions the agent can choose. The order is shared with rl/kittens_env.py and the exported policy.
const val N_ACTIONS = 8   // 0 draw, 1 skip, 2 attack, 3 shuffle, 4 see the future, 5 favor, 6 don't nope, 7 nope

// Size of the observation vector built by RLPlayer.observe(). Changing it means retraining.
const val N_OBS = 23

// What the game sends to Python at every decision (and once more when the game ends)
class Step(
    @JvmField val obs: FloatArray,
    @JvmField val mask: BooleanArray,
    @JvmField val reward: Float,
    @JvmField val done: Boolean,
)

/*
 * Player driven by a policy: it turns the game state into numbers (observe), lists the legal actions (mask)
 * and lets `decide` pick one.
 *  - Training: `decide` hands the state to Python and waits for its answer (EnvBridge).
 *  - Playing: `decide` runs the exported network (MlpPolicy, player type "ppo").
 */
class RLPlayer(
    name: String,
    private val decide: (obs: FloatArray, mask: BooleanArray) -> Int,
) : Player(name) {
    override val isHuman = false

    // Last game info seen in act(). nopes() gets no Game, so it reuses these values.
    private var deckSize = 0
    private var aliveCount = 0
    private var turnsLeft = 1
    // Saw an Exploding Kitten on top with See the Future (forgotten after drawing or shuffling)
    private var danger = false

    /*
     * Observation (N_OBS numbers):
     *   0-12  number of cards of each type in hand (CardType order)
     *   13    deck size / 10
     *   14    alive players
     *   15    chance that the next card is an Exploding Kitten ((alive - 1) / deck size)
     *   16    turns left (2 after being attacked)
     *   17    saw an Exploding Kitten on top
     *   18    answering a Nope question
     *   19-22 only when answering a Nope: it's my action, it targets me, it's already noped, it's an Attack
     */
    fun observe(nope: Action? = null, alreadyNoped: Boolean = false): FloatArray {
        val obs = FloatArray(N_OBS)
        CardType.entries.forEachIndexed { i, card -> obs[i] = count(card).toFloat() }
        obs[13] = deckSize / 10f
        obs[14] = aliveCount.toFloat()
        obs[15] = if (deckSize > 0) (aliveCount - 1).toFloat() / deckSize else 1f
        obs[16] = turnsLeft.toFloat()
        obs[17] = if (danger) 1f else 0f
        if (nope != null) {
            obs[18] = 1f
            obs[19] = if (nope.actor == this) 1f else 0f
            obs[20] = if (nope.target == this) 1f else 0f
            obs[21] = if (alreadyNoped) 1f else 0f
            obs[22] = if (nope.card == CardType.ATTACK && nope.kittens == null) 1f else 0f
        }
        return obs
    }

    private fun ask(obs: FloatArray, legal: List<Int>): Int {
        val mask = BooleanArray(N_ACTIONS) { it in legal }
        val action = decide(obs, mask)
        // Never trust the answer blindly: an illegal action would play a card we don't have
        return if (action in legal) action else legal.first()
    }

    override fun act(game: Game): Action {
        deckSize = game.getDeckSize()
        aliveCount = game.getAlivePlayersSize()
        turnsLeft = game.getTurnsLeft()
        // Favor goes to the rival with most cards (hand size is public information)
        val rival = game.getTargetsFor(this).maxByOrNull { it.hand.size }

        val legal = mutableListOf(0)
        if (has(CardType.SKIP)) legal.add(1)
        if (has(CardType.ATTACK)) legal.add(2)
        if (has(CardType.SHUFFLE)) legal.add(3)
        if (has(CardType.SEE_THE_FUTURE) && deckSize > 0) legal.add(4)
        if (has(CardType.FAVOR) && rival != null) legal.add(5)

        return when (ask(observe(), legal)) {
            1 -> Action(this, ActionType.PLAY_CARD, CardType.SKIP)
            2 -> Action(this, ActionType.PLAY_CARD, CardType.ATTACK)
            3 -> { danger = false; Action(this, ActionType.PLAY_CARD, CardType.SHUFFLE) }
            4 -> Action(this, ActionType.PLAY_CARD, CardType.SEE_THE_FUTURE)
            5 -> Action(this, ActionType.PLAY_CARD, CardType.FAVOR, target = rival)
            else -> { danger = false; Action(this, ActionType.DRAW) }
        }
    }

    override fun nopes(action: Action, alreadyNoped: Boolean) =
        ask(observe(action, alreadyNoped), listOf(6, 7)) == 7

    override fun sawFuture(cards: List<CardType>) {
        danger = cards.firstOrNull() == CardType.EXPLODING_KITTEN
    }

    // Not learnt yet: random choices
    override fun favor(action: Action) = hand.random()
    override fun chooseCard(discardPile: List<CardType>) = discardPile.random()
    override fun explodingKittenPosition(game: Game) = (0..game.getDeckSize()).random()
}

/*
 * Training environment used from Python through JPype (rl/kittens_env.py).
 * Each game runs in its own thread; RLPlayer and Python take turns through two SynchronousQueue.
 */
class EnvBridge(private val rivals: Array<String>) {
    private lateinit var toPython: SynchronousQueue<Step>
    private lateinit var fromPython: SynchronousQueue<Int>

    // Starts a new game and returns the agent's first decision
    fun reset(): Step {
        val out = SynchronousQueue<Step>()
        val inp = SynchronousQueue<Int>()
        toPython = out
        fromPython = inp

        val agent = RLPlayer("RL") { obs, mask ->
            out.put(Step(obs, mask, 0f, false))
            inp.take()
        }

        // The agent takes a random seat among the rivals
        val seat = (0..rivals.size).random()
        val types = rivals.toMutableList().apply { add(seat, "rl") }
        val config = GameConfig(types.mapIndexed { i, t -> PlayerSpec(t, "P$i") }.toMutableList())
        config.verbose = false
        val game = Game(config) { spec -> if (spec.type == "rl") agent else createPlayer(spec) }

        thread(isDaemon = true) {
            val winner = game.run()
            val reward = if (winner === agent) 1f else -1f
            out.put(Step(agent.observe(), BooleanArray(N_ACTIONS) { true }, reward, true))
        }
        return receive()
    }

    // Plays `action` and returns the next decision (or the end of the game)
    fun step(action: Int): Step {
        check(fromPython.offer(action, 5, TimeUnit.SECONDS)) { "The game is not responding" }
        return receive()
    }

    private fun receive(): Step =
        toPython.poll(5, TimeUnit.SECONDS) ?: error("The game is not responding")
}
