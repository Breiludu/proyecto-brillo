import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * Ejecuta en Kotlin puro (sin librerías) una red MLP entrenada en Python (dqn.py o ppo.py).
 * Con DQN la salida son valores Q; con PPO, las puntuaciones (logits) de la política. En ambos
 * casos se juega la acción legal con el valor más alto.
 * Sirve igual en el PC que en Android: en la app basta con
 *     MlpPolicy(assets.open("dqn_kittens.bin").readBytes())
 *
 * Formato del .bin (little-endian), lo escribe dqn.py:
 *   "EKQN", int32 versión = 1, int32 nº capas,
 *   por capa: int32 salidas, int32 entradas, pesos float32 [salidas x entradas], sesgos float32 [salidas]
 *   ReLU entre capas; la última capa da un valor Q por acción.
 */
class MlpPolicy(bytes: ByteArray) {
    private class Layer(val nOut: Int, val nIn: Int, val w: FloatArray, val b: FloatArray)

    private val layers: List<Layer>

    init {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4).also { buf.get(it) }
        require(String(magic, Charsets.US_ASCII) == "EKQN") { "No es un modelo EKQN" }
        val version = buf.int
        require(version == 1) { "Versión de modelo no soportada: $version" }
        layers = List(buf.int) {
            val nOut = buf.int
            val nIn = buf.int
            Layer(nOut, nIn, FloatArray(nOut * nIn) { buf.float }, FloatArray(nOut) { buf.float })
        }
        require(layers.first().nIn == Obs.SIZE && layers.last().nOut == Acts.N) {
            "El modelo espera ${layers.first().nIn} entradas y ${layers.last().nOut} acciones, " +
            "pero Bridge.kt usa ${Obs.SIZE} y ${Acts.N}: hay que reentrenarlo"
        }
    }

    // Valores Q de todas las acciones
    fun forward(obs: FloatArray): FloatArray {
        var h = obs
        layers.forEachIndexed { li, l ->
            val out = FloatArray(l.nOut)
            for (o in 0 until l.nOut) {
                var s = l.b[o]
                val off = o * l.nIn
                for (i in 0 until l.nIn) s += l.w[off + i] * h[i]
                out[o] = if (li < layers.size - 1 && s < 0f) 0f else s
            }
            h = out
        }
        return h
    }

    // Acción legal con mayor valor Q (para usar como `decide` de RLPlayer)
    fun decide(obs: FloatArray, mask: BooleanArray): Int {
        val q = forward(obs)
        var best = -1
        for (a in mask.indices) if (mask[a] && (best < 0 || q[a] > q[best])) best = a
        return best
    }

    companion object {
        private val cache = HashMap<String, MlpPolicy>()

        // Carga un modelo desde disco una sola vez y lo reutiliza en todas las partidas
        @Synchronized
        fun cached(path: String): MlpPolicy = cache.getOrPut(path) {
            val f = File(path)
            if (!f.exists()) fail("Model not found ($path). Train it with: make train-dqn / make train-ppo")
            MlpPolicy(f.readBytes())
        }
    }
}
