# Mecha Corta (app Android)

Juego para móvil contra los agentes del proyecto. Usa el motor y los modelos de la raíz del
repositorio: Gradle los copia al compilar, así que aquí no hay reglas duplicadas.

`MechaCorta.apk` es la versión ya compilada. Cópiala al móvil y ábrela (Android 7 o posterior).

## Compilar

Hace falta JDK 17 y el SDK de Android (plataforma 35). Crea `local.properties` con la ruta del SDK,
por ejemplo `sdk.dir=C\:/Users/tu_usuario/Android/Sdk`, y ejecuta desde esta carpeta:

    ./gradlew assembleDebug testDebugUnitTest

El APK queda en `app/build/outputs/apk/debug/app-debug.apk`.

## Actualizar un agente

Sustituye su `.bin` en `modelos/` y vuelve a compilar. Si cambian la observación o las acciones de
`Bridge.kt`, hay que reentrenar antes.

## Código

- `GameSession.kt`: une el motor con la interfaz (hilo de la partida, jugador humano, registro).
- `MainActivity.kt`: pantallas.
- `Cards.kt` y `CardView.kt`: nombres, textos y dibujos de las cartas.
