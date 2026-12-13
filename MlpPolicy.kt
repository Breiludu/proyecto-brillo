import java.io.File
import kotlin.math.tanh

/*
 * Policy network trained with PPO in Python (rl/train.py), run here without any library.
 *
 * It is a multilayer perceptron: every layer computes W·x + b, and the hidden layers apply tanh.
 * The last layer gives one score (logit) per action; the agent plays the legal action with the highest one.
 *
 * Weights file (written by rl/train.py), whitespace separated numbers, lines starting with '#' ignored:
 *   N_OBS N_ACTIONS number_of_layers
 *   for each layer:  outputs inputs activation(0 = linear, 1 = tanh)
 *                    weights (outputs rows of `inputs` numbers)
 *                    biases (`outputs` numbers)
 */
class MlpPolicy private constructor(private val layers: List<Layer>) {

    private class Layer(val w: Array<FloatArray>, val b: FloatArray, val tanh: Boolean)

    fun logits(obs: FloatArray): FloatArray {
        var x = obs
        for (layer in layers) {
            x = FloatArray(layer.b.size) { i ->
                var sum = layer.b[i]
                val row = layer.w[i]
                for (j in row.indices) sum += row[j] * x[j]
                if (layer.tanh) tanh(sum) else sum
            }
        }
        return x
    }

    // Legal action with the highest score
    fun decide(obs: FloatArray, mask: BooleanArray): Int {
        val scores = logits(obs)
        return mask.indices.filter { mask[it] }.maxBy { scores[it] }
    }

    companion object {
        // Each game creates its players again: load every file only once
        private val cache = mutableMapOf<String, MlpPolicy>()

        @JvmStatic   // so Python (JPype) can call MlpPolicy.load(...)
        fun load(path: String): MlpPolicy = synchronized(cache) {
            cache.getOrPut(path) { read(path) }
        }

        private fun read(path: String): MlpPolicy {
            val file = File(path)
            if (!file.exists()) fail("PPO weights not found ($path). Train them with 'make train'.")

            val numbers = file.readLines()
                .filter { !it.trimStart().startsWith("#") }
                .flatMap { it.split(Regex("\\s+")) }
                .filter { it.isNotEmpty() }
                .iterator()
            fun nextInt() = numbers.next().toInt()
            fun nextFloat() = numbers.next().toFloat()

            val nObs = nextInt()
            val nActions = nextInt()
            if (nObs != N_OBS || nActions != N_ACTIONS) {
                fail("$path expects $nObs inputs and $nActions actions, but the game uses $N_OBS and $N_ACTIONS. Retrain it.")
            }

            val layers = List(nextInt()) {
                val outputs = nextInt()
                val inputs = nextInt()
                val tanh = nextInt() == 1
                val w = Array(outputs) { FloatArray(inputs) { nextFloat() } }
                val b = FloatArray(outputs) { nextFloat() }
                Layer(w, b, tanh)
            }
            return MlpPolicy(layers)
        }
    }
}
