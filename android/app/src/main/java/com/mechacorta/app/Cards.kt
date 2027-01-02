package com.mechacorta.app

import CardType
import CardType.*

/*
 * Nombres y textos propios de la app. El motor sigue usando CardType, así que los agentes
 * no notan la diferencia.
 */

val CardType.title: String
    get() = when (this) {
        EXPLODING_KITTEN -> "Bomba"
        DEFUSE -> "Tijeras"
        ATTACK -> "Doble turno"
        SKIP -> "Paso"
        FAVOR -> "Préstamo"
        SHUFFLE -> "Mezclar"
        SEE_THE_FUTURE -> "Linterna"
        NOPE -> "Veto"
        TACOCAT -> "Tornillo"
        CATTERMELON -> "Imán"
        BEARD_CAT -> "Pila"
        HAIRY_POTATO_CAT -> "Muelle"
        RAINBOW_RALPHING_CAT -> "Bombilla"
    }

val CardType.help: String
    get() = when (this) {
        EXPLODING_KITTEN -> "Si la robas y no tienes Tijeras, quedas eliminado."
        DEFUSE -> "Se usan solas al robar una Bomba. Después la escondes en el mazo."
        ATTACK -> "Terminas tu turno sin robar y el siguiente juega dos."
        SKIP -> "Terminas este turno sin robar."
        FAVOR -> "Un rival te da una carta, la que él elija."
        SHUFFLE -> "Baraja el mazo."
        SEE_THE_FUTURE -> "Miras las tres primeras cartas del mazo."
        NOPE -> "Anula la jugada de otro. Te preguntaremos cuando puedas usarlo."
        else -> "Pieza. Con dos iguales robas una carta al azar; con tres, pides una; con cinco distintas, recuperas una de los descartes."
    }

val CardType.color: Int
    get() = when (this) {
        EXPLODING_KITTEN -> 0xFFD8432F.toInt()
        DEFUSE -> 0xFF3E9B5F.toInt()
        ATTACK -> 0xFFE0702A.toInt()
        SKIP -> 0xFF3A7CB8.toInt()
        FAVOR -> 0xFFB0568F.toInt()
        SHUFFLE -> 0xFF7A68B3.toInt()
        SEE_THE_FUTURE -> 0xFFC9971F.toInt()
        NOPE -> 0xFF9B2F3F.toInt()
        else -> 0xFF6B7B78.toInt()
    }
