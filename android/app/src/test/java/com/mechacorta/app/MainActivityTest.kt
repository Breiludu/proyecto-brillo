package com.mechacorta.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.random.Random

/* Juega en la pantalla real, tocando botones y cartas, hasta terminar varias partidas. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainActivityTest {
    private val out = File("build/capturas").apply { mkdirs() }

    private fun all(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else emptyList()

    private fun MainActivity.views() = all(window.decorView).filter { it.isShown }
    private fun MainActivity.buttons() = views().filterIsInstance<TextView>().filter { it.hasOnClickListeners() }
    private fun MainActivity.tap(label: String) = buttons().first { it.text.toString() == label }.performClick()

    private fun MainActivity.shot(name: String) {
        val v = window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        File(out, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun partidasCompletasEnPantalla() {
        val rnd = Random(3)
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.delayMs = 0
        shadowOf(Looper.getMainLooper()).idle()
        activity.shot("00_inicio")
        activity.tap("Añadir rival")
        shadowOf(Looper.getMainLooper()).idle()
        activity.tap("Jugar")

        val seen = mutableSetOf<String>()
        var games = 0
        var idle = 0
        while (games < 12) {
            shadowOf(Looper.getMainLooper()).idle()
            val labels = activity.buttons().map { it.text.toString() }
            if ("Otra partida" in labels) {
                if (seen.add("fin")) activity.shot("fin")
                games++
                activity.tap("Otra partida")
                continue
            }
            // Préstamo y descartes: solo hay cartas para elegir, sin botones
            val texts = activity.views().filterIsInstance<TextView>().map { it.text.toString() }
            val pick = listOf("te pide una carta", "Elige una carta").firstOrNull { q -> texts.any { q in it } }
            if (pick != null) {
                if (seen.add(pick)) activity.shot("p_" + pick.replace(' ', '_'))
                activity.views().filterIsInstance<CardView>()
                    .filter { it.hasOnClickListeners() && it.layoutParams.height == 208 }.random(rnd).performClick()
                idle = 0
                continue
            }
            if (labels.isEmpty() || labels == listOf("Salir")) {
                if (labels.isNotEmpty() && seen.add("fuera")) activity.shot("fuera")
                check(++idle < 5000) { "pantalla bloqueada" }
                Thread.sleep(2)
                continue
            }
            assertTrue("error en pantalla", "Volver" !in labels)
            idle = 0
            val kind = labels.first().replace(Regex("[^A-Za-zÁ-ú ]"), "").trim()
            if (seen.add(kind)) activity.shot("p_" + kind.replace(' ', '_'))
            val cards = activity.views().filterIsInstance<CardView>().filter { it.hasOnClickListeners() }
            // En mi turno, la mitad de las veces toco una carta; el resto, un botón cualquiera
            val targets: List<View> = if (cards.isNotEmpty() && rnd.nextInt(3) > 0) cards else activity.buttons()
            targets.random(rnd).performClick()
        }
        println("Pantallas vistas: $seen")
        assertTrue(seen.containsAll(listOf("Robar carta", "Jugar", "Arriba", "Vale", "fin")))
    }
}
