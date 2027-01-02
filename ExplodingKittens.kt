import kotlin.random.Random

// ---------------------------------------------------------------- Cartas

enum class CardType(val label: String, val isCat: Boolean = false) {
    EXPLODING_KITTEN("Exploding Kitten"),
    DEFUSE("Defuse"),
    ATTACK("Attack"),
    SKIP("Skip"),
    FAVOR("Favor"),
    SHUFFLE("Shuffle"),
    SEE_THE_FUTURE("See the Future"),
    NOPE("Nope"),
    TACOCAT("Tacocat", isCat = true),
    CATTERMELON("Cattermelon", isCat = true),
    BEARD_CAT("Beard Cat", isCat = true),
    HAIRY_POTATO_CAT("Hairy Potato Cat", isCat = true),
    RAINBOW_RALPHING_CAT("Rainbow-Ralphing Cat", isCat = true);

    fun getDesc(): String {
        when(this) {
            EXPLODING_KITTEN -> return "If you draw it without Defuse, kaboom"
            DEFUSE           -> return "Saves you from an Exploding Kitten"
            ATTACK           -> return "Ends turn without drawing; next player gets two turns"
            SKIP             -> return "Ends turn without drawing"
            FAVOR            -> return "Another player gives you a card of his choice"
            SHUFFLE          -> return "Shuffles the deck"
            SEE_THE_FUTURE   -> return "See the first three cards of the deck"
            NOPE             -> return "Denies an acction (only as a response)"
            else             -> return "Play them in groups to steal cards"
        }
    }

    companion object {
        // Accepts the card label ignoring case, hyphens and extra spaces. Returns null if unknown.
        fun fromString(str: String): CardType? {
            fun normalize(s: String) = s.lowercase().replace('-', ' ').split(" ").filter { it.isNotEmpty() }.joinToString(" ")
            val wanted = normalize(str)
            return entries.firstOrNull { normalize(it.label) == wanted }
        }
    }
}

class Deck {
    private val cards = mutableListOf<CardType>()

    fun getSize(): Int = cards.size
    fun draw(): CardType = cards.removeAt(0)
    fun peek(n: Int): List<CardType> = cards.take(n)
    fun shuffle() = cards.shuffle()
    fun insert(card: CardType, index: Int) = cards.add(index.coerceIn(0, cards.size), card)
    fun addAll(newCards: List<CardType>) { cards.addAll(newCards) }
}

// ---------------------------------------------------------------- Acciones

enum class ActionType {
    DRAW,
    PLAY_CARD,
    PLAY_KITTENS;
}

data class Action(
    val actor: Player,
    val type: ActionType,

    // Played card / Requested card (if played kittens)
    val card: CardType? = null,
    // Kittens played
    val kittens: List<CardType>? = null,
    // Target player of the action
    val target: Player? = null
);
 
enum class TurnResult {
    DREW,
    DEFUSED,
    SKIPPED,
    ATTACKED,
    EXPLODED;
}

data class ActionRecord(
    val action: Action,
    val defused: Boolean = false,
    val exploded: Boolean = false,

    val noped: Boolean = false,
    // TODO: nopedBy
    // val nopedBy: List<Player>?,
)

// ---------------------------------------------------------------- Eventos

// What happens in a game, for interfaces that don't read the console (the Android app).
// 'card' may be private (drawn or stolen cards): the interface decides who can see it.
enum class EventType {
    TURN,       // player starts a turn
    PLAY,       // player plays 'action' (before the Nope round)
    NOPE,       // player plays a Nope
    CANCELLED,  // 'action' ended up noped
    DRAW,       // player draws 'card'
    KITTEN,     // player draws an Exploding Kitten...
    DEFUSE,     // ...and defuses it
    HIDDEN,     // ...and hides it again in the deck
    EXPLODE,    // ...or explodes
    TRANSFER,   // player gets 'card' from 'other'
    NOTHING,    // player gets nothing from 'other'
    TAKE,       // player takes 'card' from the discard pile
    WIN;
}

data class GameEvent(
    val type: EventType,
    val player: Player,
    val other: Player? = null,
    val card: CardType? = null,
    val action: Action? = null,
)

// ---------------------------------------------------------------- Juego

class Game(
    private val config: GameConfig,
    // Called from the game thread every time something happens
    private val onEvent: (GameEvent) -> Unit = {},
    // Crea cada jugador a partir de su spec. Permite inyectar jugadores externos (p. ej. RLPlayer).
    playerFactory: (PlayerSpec) -> Player = ::createPlayer,
) {
    private val players = mutableListOf<Player>()
    private val deck = Deck()
    private val discardPile = mutableListOf<CardType>()
    private val history = mutableListOf<ActionRecord>()
    private var playerTurn = 0
    // Turns the current player still has to play (2 after an Attack)
    private var turnsLeft = 1

    private var verbose = true
    private var delay = 600

    private fun alivePlayers(): List<Player> = players.filter { it.alive }
    private fun targetsFor(p: Player) = alivePlayers().filter { it != p && it.hand.isNotEmpty() }

    init {
        // Config
        players.addAll(config.players.map { playerFactory(it) })
        verbose = config.verbose
        delay = config.delay

        // Inicializar mazo y manos de jugadores
        val fullDeck = mutableListOf<CardType>()
        fun add(card: CardType, n: Int) = repeat(n) { fullDeck.add(card) }

        add(CardType.ATTACK, 4);    add(CardType.SKIP, 4);
        add(CardType.FAVOR, 4);     add(CardType.SHUFFLE, 4);
        add(CardType.NOPE, 5);      add(CardType.SEE_THE_FUTURE, 5);

        add(CardType.TACOCAT, 4);   add(CardType.CATTERMELON, 4);
        add(CardType.BEARD_CAT, 4); add(CardType.HAIRY_POTATO_CAT, 4);
        add(CardType.RAINBOW_RALPHING_CAT, 4);

        fullDeck.shuffle()

        // Cada jugador: 1 Defuse + 7 cartas
        players.forEach { p ->
            p.hand.add(CardType.DEFUSE)
            repeat(7) { p.hand.add(fullDeck.removeAt(0)) }
        }
        deck.addAll(fullDeck)
        // 6 Defuse en total, como mucho 2 vuelven al mazo
        repeat(minOf(2, 6 - players.size)) { deck.insert(CardType.DEFUSE, 0) }
        // Gatitos explosivos: uno menos que jugadores
        repeat(players.size - 1) { deck.insert(CardType.EXPLODING_KITTEN, 0) }

        deck.shuffle()

        // Random starting player, so seat order doesn't bias the results
        playerTurn = Random.nextInt(players.size)

        players.forEach { it.onGameStart(this) }

        // !! CHEATS !!
        // players[0].hand.add(CardType.TACOCAT)
        // players[0].hand.add(CardType.CATTERMELON)
        // players[0].hand.add(CardType.BEARD_CAT)
        // players[0].hand.add(CardType.HAIRY_POTATO_CAT)
        // players[0].hand.add(CardType.RAINBOW_RALPHING_CAT)
    }

    fun run(): Player {
        turnsLeft = 1

        while (alivePlayers().size > 1) {
            val player = players[playerTurn]

            when (playTurn(player, turnsLeft)) {
                TurnResult.DREW, TurnResult.DEFUSED, TurnResult.SKIPPED -> {
                    turnsLeft--
                    if (turnsLeft == 0) { advance(); turnsLeft = 1 }
                }

                TurnResult.ATTACKED -> { advance(); turnsLeft = 2 }

                TurnResult.EXPLODED -> { advance(); turnsLeft = 1 }
            }
        }

        val winner = alivePlayers().first()

        vprintln("\n==============================================")
        onEvent(GameEvent(EventType.WIN, winner))
        vprintln("  ${winner.name} wins the game!")
        vprintln("==============================================")

        return winner
    }

    // Siguiente jugador (vivo)
    private fun advance() {
        do { playerTurn = (playerTurn + 1) % players.size } while (!players[playerTurn].alive)
    }

    private fun vprintln(msg: String) {
        if(verbose) { println(msg) }
    }

    private fun announce(player: Player, msg: String) {
        vprintln(msg)
        if(verbose) {
            if (!player.isHuman) Thread.sleep(delay.toLong())
        }
    }

    private fun playTurn(player: Player, turnsLeft: Int): TurnResult {
        onEvent(GameEvent(EventType.TURN, player))
        // Print turn info
        vprintln("\n----------------------------------------------")
        val extra = if (turnsLeft > 1) " (le quedan $turnsLeft turnos)" else ""
        vprintln("Turn of ${player.name}$extra")
        vprintln("Cards in the deck: ${deck.getSize()}")
        alivePlayers().forEach { vprintln("  ${it.name}: ${it.hand.size} cards") }

        while (true) {
            val action = player.act(this)

            // Draw (can't be noped)
            if(action.type == ActionType.DRAW) {
                val result = drawCard(player)

                if(result == TurnResult.DEFUSED) {
                    history.add(ActionRecord(action, defused = true))
                } else if(result == TurnResult.EXPLODED){
                    history.add(ActionRecord(action, exploded = true))
                } else {
                    history.add(ActionRecord(action))
                }

                return result
            }

            // Remove from player hand
            if(action.card != null && action.kittens == null) {
                player.hand.remove(action.card)
                discardPile.add(action.card)
            }
            if(action.kittens != null) {
                for (kitten in action.kittens) {
                    player.hand.remove(kitten)
                    discardPile.add(kitten)
                }
            }
            
            onEvent(GameEvent(EventType.PLAY, player, other = action.target, card = action.card, action = action))

            // Nope round
            if(doNopeRound(action)) {
                history.add(ActionRecord(action, noped = true))
                onEvent(GameEvent(EventType.CANCELLED, player, action = action))
                continue
            }
            history.add(ActionRecord(action))

            when(action.type) {
                ActionType.DRAW         -> {} // ya gestionado arriba
                ActionType.PLAY_KITTENS -> { playKittens(player, action) }
                ActionType.PLAY_CARD    -> {
                    val result = playCard(player, action)
                    if(result != null) { return result }
                }
            }
        }
    }

    // Player draws a card from the deck
    private fun drawCard(player: Player): TurnResult {
        val card = deck.draw()

        // Normal card
        if (card != CardType.EXPLODING_KITTEN) {
            player.hand.add(card)
            onEvent(GameEvent(EventType.DRAW, player, card = card))
            announce(player, "${player.name} draws a card.")
            if (player.isHuman) vprintln("You drew: ${card.label}")
            return TurnResult.DREW
        }

        onEvent(GameEvent(EventType.KITTEN, player))
        // Exploding Kitten defused
        announce(player, "¡¡${player.name} drew an EXPLODING KITTEN!!")
        if (player.has(CardType.DEFUSE)) {
            player.hand.remove(CardType.DEFUSE)
            onEvent(GameEvent(EventType.DEFUSE, player))
            announce(player, "${player.name} uses a Defuse and deactivates the kitten.")

            val newPosition = player.explodingKittenPosition(this)
            deck.insert(CardType.EXPLODING_KITTEN, newPosition)
            onEvent(GameEvent(EventType.HIDDEN, player))
            announce(player, "${player.name} hides the kitten again in the deck...")
            return TurnResult.DEFUSED
        }

        // Exploding Kitten actually exploded
        announce(player, "BOOM. ${player.name} was blown up by a kitten.")
        player.alive = false
        player.hand.clear()
        onEvent(GameEvent(EventType.EXPLODE, player))
        return TurnResult.EXPLODED
    }

    // Card played logic
    private fun playCard(player: Player, action: Action): TurnResult? {
        val card = action.card!!
        var target: Player? = action.target

        val targetText = target?.let { " to ${it.name}" } ?: ""
        announce(player, "${player.name} plays ${card.label}$targetText.")

        when (card) {
            CardType.SKIP -> return TurnResult.SKIPPED
            CardType.ATTACK -> return TurnResult.ATTACKED
            CardType.SEE_THE_FUTURE -> player.sawFuture(deck.peek(3))
            CardType.SHUFFLE -> {
                deck.shuffle()
                announce(player, "The deck has been shuffled.")
            }
            CardType.FAVOR -> {
                if(target!!.hand.isEmpty()) {
                    onEvent(GameEvent(EventType.NOTHING, player, other = target))
                    announce(player, "${target.name} has no cards to give.")
                } else {
                    val given = target.favor(action)
                    target.hand.remove(given)
                    player.hand.add(given)
                    onEvent(GameEvent(EventType.TRANSFER, player, other = target, card = given, action = action))
                    announce(player, "${target.name} gives a card to ${player.name}.")
                    if (player.isHuman) vprintln("You received: ${given.label}")
                }
            }
            else -> {}
        }
        return null
    }

    // Kittens played logic
    private fun playKittens(player: Player, action: Action) {
        when(action.kittens!!.size) {
            2 -> {
                val target = action.target!!
                announce(player, "${player.name} plays a pair of ${action.kittens[0].label} against ${target.name}.")
                if(target.hand.isEmpty()) {
                    onEvent(GameEvent(EventType.NOTHING, player, other = target))
                    announce(player, "${target.name} has no cards to steal.")
                    return
                }
                val stolen = target.hand.removeAt(Random.nextInt(target.hand.size))
                player.hand.add(stolen)
                onEvent(GameEvent(EventType.TRANSFER, player, other = target, card = stolen, action = action))
                announce(player, "${player.name} steals a card from ${target.name}.")
                if (player.isHuman) vprintln("You stole: ${stolen.label}")
                if (target.isHuman) vprintln("[${target.name}] They stole you: ${stolen.label}")
            }

            3 -> {
                val target = action.target!!
                announce(player, "${player.name} plays a trio of ${action.kittens[0].label} against ${target.name}.")
                announce(player, "${player.name} requests the card ${action.card!!.label}.")
                if(target.has(action.card)) {
                    target.hand.remove(action.card)
                    player.hand.add(action.card)
                    onEvent(GameEvent(EventType.TRANSFER, player, other = target, card = action.card, action = action))
                    announce(player, "${player.name} steals a card from ${target.name}.")
                    if (player.isHuman) vprintln("You stole: ${action.card.label}")
                    if (target.isHuman) vprintln("[${target.name}] They stole you: ${action.card.label}")
                } else {
                    onEvent(GameEvent(EventType.NOTHING, player, other = target, card = action.card))
                }
            }

            5 -> {
                announce(player, "${player.name} plays five kittens.")
                announce(player, "${player.name} takes a card from the discard pile.")
                val chosen = player.chooseCard(discardPile)
                discardPile.remove(chosen)
                player.hand.add(chosen)
                onEvent(GameEvent(EventType.TAKE, player, card = chosen))
            }
        }
    }

    // Nope round
    private fun doNopeRound(action: Action): Boolean {
        var noped = false
        var last = action.actor
        outer@ while(true) {
            val nopingPlayers = alivePlayers().filter {
                it.has(CardType.NOPE) && it != last
            }

            for (np in nopingPlayers) {
                if(np.nopes(action, noped)) {
                    vprintln("${np.name} noped the action.")
                    noped = !noped
                    last = np
                    np.hand.remove(CardType.NOPE)
                    discardPile.add(CardType.NOPE)
                    onEvent(GameEvent(EventType.NOPE, np, action = action))
                    continue@outer
                }
            }
            break
        }
        return noped
    }

    // --- Getters -> Public info players can get from game ---

    // TODO: expose turn order / nex player to play

    public fun getPlayersSize(): Int = players.size
    public fun getAlivePlayersSize(): Int = alivePlayers().size
    public fun getDeckSize(): Int = deck.getSize()
    public fun getHistory(): List<ActionRecord> = history
    public fun getDiscardPile(): List<CardType> = discardPile
    public fun getTurnsLeft(): Int = turnsLeft
    public fun getCurrentPlayer(): Player = players[playerTurn]
    // Orden de asientos. Ojo: expone las manos; el RLPlayer solo lee alive y hand.size
    public fun getPlayers(): List<Player> = players

    // TODO: this makes hand contents vissible !!
    public fun getTargetsFor(player: Player): List<Player> {
        return alivePlayers().filter { it != player && it.hand.size > 0 }
    }
}

