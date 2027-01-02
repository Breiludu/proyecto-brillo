package com.mechacorta.app

import ActionType
import CardType
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.random.Random

private const val FILL = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

class MainActivity : Activity() {
    internal var delayMs = 750L           // pausa entre jugadas de los rivales (las pruebas la quitan)
    private var rivals = mutableListOf(Rival.PPO, Rival.DQN)
    private var session: GameSession? = null

    // Mesa
    private lateinit var rivalRow: LinearLayout
    private lateinit var deckCard: CardView
    private lateinit var deckText: TextView
    private lateinit var discardCard: CardView
    private lateinit var discardText: TextView
    private lateinit var log: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var panel: LinearLayout
    private lateinit var handRow: LinearLayout

    private var state: Snapshot? = null
    private var act: Ask.Act? = null      // no es null mientras espera mi jugada
    private var selected: CardType? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showSetup()
    }

    override fun onDestroy() {
        session?.stop()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (session == null) { @Suppress("DEPRECATION") super.onBackPressed(); return }
        AlertDialog.Builder(this)
            .setMessage("¿Abandonar la partida?")
            .setPositiveButton("Abandonar") { _, _ -> showSetup() }
            .setNegativeButton("Seguir jugando", null)
            .show()
    }

    // ------------------------------------------------ Pantalla inicial

    private fun showSetup() {
        session?.stop()
        session = null
        val root = column().apply { setPadding(dp(20), dp(28), dp(20), dp(20)) }
        root.addView(text("Mecha Corta", 34f, CREAM, bold = true))
        root.addView(text("Roba cartas y no robes la Bomba. Gana quien quede en pie.", 16f, MUTED), margins(top = 4, bottom = 24))

        root.addView(text("Rivales", 18f, CREAM, bold = true), margins(bottom = 8))
        rivals.forEachIndexed { i, rival ->
            val row = row()
            row.addView(button(rival.label, TABLE_LIGHT, CREAM) { chooseRival(i) }.apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
            }, LinearLayout.LayoutParams(0, dp(52), 1f))
            if (rivals.size > 1) {
                row.addView(button("Quitar", TABLE, MUTED) { rivals.removeAt(i); showSetup() }.apply {
                    contentDescription = "Quitar rival ${i + 1}"
                }, LinearLayout.LayoutParams(WRAP, dp(52)))
            }
            root.addView(row, margins(bottom = 8))
        }
        if (rivals.size < 4) {
            root.addView(button("Añadir rival", TABLE, FUSE) { rivals.add(Rival.AGRESIVO); showSetup() },
                LinearLayout.LayoutParams(WRAP, dp(48)))
        }
        root.addView(button("Jugar", FUSE, TABLE) { startGame() }, LinearLayout.LayoutParams(FILL, dp(56)).apply { topMargin = dp(24) })
        root.addView(button("Cómo se juega", TABLE, MUTED) { showHelp() }, LinearLayout.LayoutParams(FILL, dp(48)).apply { topMargin = dp(8) })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun chooseRival(i: Int) {
        AlertDialog.Builder(this)
            .setTitle("Rival ${i + 1}")
            .setSingleChoiceItems(Rival.entries.map { it.label }.toTypedArray(), rivals[i].ordinal) { dialog, which ->
                rivals[i] = Rival.entries[which]
                dialog.dismiss()
                showSetup()
            }
            .show()
    }

    private fun showHelp() {
        val rules = "En tu turno juega las cartas que quieras y termina robando una. " +
            "Si robas una Bomba sin tener Tijeras, quedas eliminado.\n\n" +
            CardType.entries.filter { !it.isCat }.joinToString("\n\n") { "${it.title}: ${it.help}" } +
            "\n\nPiezas (${Snapshot.CATS.joinToString(", ") { it.title }}): con dos iguales robas una carta al azar a un rival; " +
            "con tres iguales le pides una concreta; con las cinco distintas recuperas una de los descartes."
        AlertDialog.Builder(this).setTitle("Cómo se juega").setMessage(rules).setPositiveButton("Entendido", null).show()
    }

    // ------------------------------------------------ Mesa

    private fun startGame() {
        session?.stop()
        buildTable()
        act = null; selected = null; state = null
        lateinit var mine: GameSession
        // Los avisos llegan del hilo de la partida; se descartan si ya hay otra en marcha
        fun onUi(block: () -> Unit) = runOnUiThread { if (session === mine) block() }
        mine = GameSession(rivals.toList(), { assets.open(it).use { f -> f.readBytes() } }, object : SessionUi {
            override fun update(state: Snapshot, line: String?) = onUi {
                clearPanel(); show(state); line?.let { addLog(it) }
                if (!state.alive) hint("Estás fuera. La partida sigue sin ti.", "Salir") { showSetup() }
            }
            override fun ask(ask: Ask, state: Snapshot) = onUi { show(state); prompt(ask) }
            override fun end(won: Boolean, winner: String) = onUi { showEnd(won, winner) }
            override fun error(t: Throwable) = onUi {
                Log.e("MechaCorta", "Error en la partida", t)
                clearPanel()
                hint("La partida se ha detenido por un error: ${t.message}", "Volver") { showSetup() }
            }
        }, delayMs)
        session = mine
        mine.start()
    }

    private fun buildTable() {
        val root = column().apply { setPadding(dp(10), dp(8), dp(10), dp(8)) }
        rivalRow = row()
        root.addView(rivalRow, LinearLayout.LayoutParams(FILL, WRAP))

        deckCard = CardView(this); deckText = text("", 13f, MUTED)
        discardCard = CardView(this); discardText = text("", 13f, MUTED)
        val center = row().apply { gravity = Gravity.CENTER }
        for ((card, label) in listOf(deckCard to deckText, discardCard to discardText)) {
            val pile = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
            pile.addView(card, LinearLayout.LayoutParams(dp(78), dp(104)))
            pile.addView(label.apply { gravity = Gravity.CENTER })
            center.addView(pile, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        root.addView(center, margins(top = 10, bottom = 6))

        log = text("", 15f, CREAM).apply { setPadding(dp(10), dp(8), dp(10), dp(8)); setLineSpacing(dp(3).toFloat(), 1f) }
        logScroll = ScrollView(this).apply { background = shape(TABLE_LIGHT); addView(log) }
        // Si el panel de abajo crece, el registro encoge: sigue mostrando lo último
        logScroll.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) logScroll.post { logScroll.scrollTo(0, log.height) }
        }
        root.addView(logScroll, LinearLayout.LayoutParams(FILL, 0, 1f))

        panel = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        root.addView(panel, margins(top = 8, bottom = 4))

        handRow = row()
        root.addView(HorizontalScrollView(this).apply { addView(handRow); isHorizontalScrollBarEnabled = false },
            LinearLayout.LayoutParams(FILL, dp(122)))
        setContentView(root)
    }

    private fun show(s: Snapshot) {
        state = s
        rivalRow.removeAllViews()
        for (r in s.rivals) {
            val box = column().apply {
                background = shape(if (r.current) FUSE else TABLE_LIGHT)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                alpha = if (r.alive) 1f else 0.45f
            }
            val ink = if (r.current) TABLE else CREAM
            box.addView(text(r.name, 14f, ink, bold = true).apply { gravity = Gravity.CENTER; maxLines = 1 })
            box.addView(text(if (!r.alive) "fuera" else if (r.cards == 1) "1 carta" else "${r.cards} cartas", 13f, ink)
                .apply { gravity = Gravity.CENTER })
            rivalRow.addView(box, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        deckCard.empty = s.deck == 0
        deckCard.count = s.deck
        deckText.text = if (s.bombs == 1) "Mazo, 1 Bomba dentro" else "Mazo, ${s.bombs} Bombas dentro"
        discardCard.empty = s.discard.isEmpty()
        discardCard.card = s.discard.lastOrNull()
        discardText.text = "Descartes (${s.discard.size})"
        showHand()
    }

    private fun showHand() {
        val s = state ?: return
        handRow.removeAllViews()
        for ((card, n) in s.hand) {
            val view = CardView(this)
            view.card = card; view.count = n; view.chosen = card == selected
            if (act != null) view.alpha = if (moves(card).isEmpty()) 0.55f else 1f
            view.setOnClickListener { select(card) }
            handRow.addView(view, LinearLayout.LayoutParams(dp(78), dp(118)))
        }
    }

    private fun addLog(line: String) {
        val lines = (log.text.split("\n").filter { it.isNotEmpty() } + line).takeLast(80)
        log.text = lines.joinToString("\n")
        logScroll.post { logScroll.scrollTo(0, log.height) }
    }

    // ------------------------------------------------ Mi turno

    private fun prompt(ask: Ask) {
        clearPanel()
        when (ask) {
            is Ask.Act -> { act = ask; selected = null; myTurn() }
            is Ask.Veto -> {
                title(ask.text + if (ask.cancelled) ". Ahora mismo está anulada." else ".")
                options(
                    (if (ask.cancelled) "Veto: que valga" else "Veto: anular") to { reply(ask, true) },
                    "Dejar pasar" to { reply(ask, false) },
                )
            }
            is Ask.Give -> { title("${ask.to} te pide una carta. ¿Cuál le das?"); cards(ask.cards) { reply(ask, it) } }
            is Ask.Take -> { title("Elige una carta de los descartes"); cards(ask.cards) { reply(ask, it) } }
            is Ask.Hide -> {
                title("¿Dónde escondes la Bomba?")
                val places = mutableListOf<Pair<String, () -> Unit>>("Arriba" to { reply(ask, 0) })
                for (d in 1..minOf(4, ask.deck - 1)) places.add("${d + 1}.ª" to { reply(ask, d) })
                places.add("Al fondo" to { reply(ask, ask.deck) })
                places.add("Al azar" to { reply(ask, Random.nextInt(ask.deck + 1)) })
                options(*places.toTypedArray())
            }
            is Ask.Future -> {
                title("Lo próximo en el mazo, empezando por arriba")
                cards(ask.cards, null)
                options("Vale" to { reply(ask, Unit) })
            }
        }
    }

    private fun reply(ask: Ask, value: Any) {
        if (session?.answer(ask, value) == true) { act = null; selected = null; clearPanel(); showHand() }
    }

    private fun play(move: Move) { act?.let { reply(it, move) } }

    private fun myTurn() {
        clearPanel(); showHand()
        val s = state!!
        title(if (s.turnsLeft > 1) "Tu turno. Te quedan ${s.turnsLeft}." else "Tu turno. Juega cartas o roba para terminar.")
        options("Robar carta" to { play(Move(ActionType.DRAW)) })
    }

    // Lo que puedo hacer con una carta: texto del botón -> acción
    private fun moves(card: CardType): List<Pair<String, () -> Unit>> {
        val s = state ?: return emptyList()
        val n = s.count(card)
        val hasTargets = s.targets.isNotEmpty()
        return when {
            card == CardType.FAVOR -> if (!hasTargets) emptyList() else
                listOf("Jugar" to { chooseTarget { play(Move(ActionType.PLAY_CARD, card, seat = it)) } })
            card.isCat -> buildList {
                if (n >= 2 && hasTargets) add("Jugar pareja" to {
                    chooseTarget { play(Move(ActionType.PLAY_KITTENS, kittens = List(2) { card }, seat = it)) }
                })
                if (n >= 3 && hasTargets) add("Jugar trío" to {
                    chooseTarget { seat ->
                        clearPanel(); title("¿Qué carta pides?")
                        cards(CardType.entries.filter { it != CardType.EXPLODING_KITTEN }) {
                            play(Move(ActionType.PLAY_KITTENS, it, List(3) { card }, seat))
                        }
                        options("Cancelar" to { cancel() })
                    }
                })
                if (s.fiveDifferent) add("Jugar las cinco piezas" to { play(Move(ActionType.PLAY_KITTENS, kittens = Snapshot.CATS)) })
            }
            card == CardType.DEFUSE || card == CardType.NOPE -> emptyList()
            else -> listOf("Jugar" to { play(Move(ActionType.PLAY_CARD, card)) })
        }
    }

    private fun select(card: CardType) {
        if (act == null) return
        if (selected == card) { cancel(); return }
        selected = card
        showHand(); clearPanel()
        title("${card.title}. ${card.help}")
        options(*(moves(card) + ("Cancelar" to { cancel() })).toTypedArray())
    }

    private fun cancel() { selected = null; myTurn() }

    private fun chooseTarget(then: (Int) -> Unit) {
        val targets = state!!.targets
        if (targets.size == 1) { then(targets[0].seat); return }
        clearPanel(); title("¿A quién?")
        options(*(targets.map { t -> t.name to { then(t.seat) } } + ("Cancelar" to { cancel() })).toTypedArray())
    }

    private fun showEnd(won: Boolean, winner: String) {
        clearPanel()
        panel.addView(text(if (won) "¡Has ganado!" else "Gana $winner", 24f, CREAM, bold = true).apply { gravity = Gravity.CENTER })
        options("Otra partida" to { startGame() }, "Cambiar rivales" to { showSetup() })
    }

    // ------------------------------------------------ Panel de preguntas

    private fun clearPanel() = panel.removeAllViews()

    private fun hint(message: String, action: String, onClick: () -> Unit) { title(message); options(action to onClick) }

    private fun title(t: String) {
        panel.addView(text(t, 15f, CREAM).apply { gravity = Gravity.CENTER }, margins(bottom = 6))
    }

    private fun options(vararg items: Pair<String, () -> Unit>) {
        val flow = FlowLayout(this, dp(6))
        items.forEachIndexed { i, (label, action) ->
            val main = i == 0 && label != "Cancelar"
            flow.addView(button(label, if (main) FUSE else TABLE_LIGHT, if (main) TABLE else CREAM, action).apply { minimumHeight = dp(48) })
        }
        panel.addView(flow, LinearLayout.LayoutParams(FILL, WRAP))
    }

    private fun cards(list: List<CardType>, onPick: ((CardType) -> Unit)?) {
        val line = row()
        for (c in list) line.addView(CardView(this).apply {
            card = c
            if (onPick != null) setOnClickListener { onPick(c) }
        }, LinearLayout.LayoutParams(dp(76), dp(104)))
        panel.addView(HorizontalScrollView(this).apply { addView(line) }, LinearLayout.LayoutParams(WRAP, WRAP))
    }

    // ------------------------------------------------ Piezas de interfaz

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    private fun margins(top: Int = 0, bottom: Int = 0) =
        LinearLayout.LayoutParams(FILL, WRAP).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
    private fun shape(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(10).toFloat() }

    private fun text(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(label: String, fill: Int, ink: Int, onClick: () -> Unit) = text(label, 16f, ink, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(8), dp(16), dp(8))
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape(fill), null)
        isFocusable = true
        setOnClickListener { onClick() }
    }
}

/* Coloca los botones en filas centradas y salta de línea cuando no caben. */
class FlowLayout(context: Context, private val gap: Int) : ViewGroup(context) {
    private fun rows(width: Int): List<List<View>> {
        val rows = mutableListOf(mutableListOf<View>())
        var x = 0
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            if (x > 0 && x + v.measuredWidth > width) { rows.add(mutableListOf()); x = 0 }
            rows.last().add(v)
            x += v.measuredWidth + gap
        }
        return rows
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val any = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (i in 0 until childCount) getChildAt(i).measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), any)
        val rows = rows(width)
        setMeasuredDimension(width, rows.sumOf { r -> r.maxOfOrNull { it.measuredHeight } ?: 0 } + gap * (rows.size - 1))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var y = 0
        for (line in rows(r - l)) {
            var x = (r - l - line.sumOf { it.measuredWidth } - gap * (line.size - 1)) / 2
            for (v in line) { v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight); x += v.measuredWidth + gap }
            y += (line.maxOfOrNull { it.measuredHeight } ?: 0) + gap
        }
    }
}
