# Agente PPO para Exploding Kittens

El agente aprende a jugar con **PPO** (*Proximal Policy Optimization*), en su variante con máscara de acciones (`MaskablePPO`, de `sb3-contrib`), para que solo pueda elegir jugadas legales.

Las reglas están solo en Kotlin. Python entrena usando el juego como motor a través de **JPype**, y la red entrenada se exporta a un fichero de texto que Kotlin ejecuta sin librerías (jugador `ppo`).

## Uso rápido (en Linux / WSL)

```bash
make train-setup   # crea rl/.venv con PyTorch (CPU), sb3-contrib, gymnasium y JPype
make train         # compila rl.jar, entrena, exporta rl/ppo_policy.txt y evalúa
```

Para usar el agente en partidas normales, en `config.txt`:

```
[player] ppo Pepo                      # usa rl/ppo_policy.txt
[player] ppo Pepo2 rl/otra_red.txt     # o cualquier otro fichero de pesos
```

Opciones del entrenamiento (`rl/.venv/bin/python rl/train.py --help`):

| Opción | Por defecto | Qué hace |
|---|---|---|
| `--steps` | 1 000 000 | Decisiones de entrenamiento |
| `--envs` | 8 | Partidas simultáneas |
| `--seed` | 0 | Semilla |
| `--eval-games` | 1000 | Partidas por fila de la evaluación |
| `--eval-only` | | Solo evalúa `rl/ppo_model.zip`, sin entrenar |

Si ya tienes un entorno virtual con las dependencias: `make train VENV=~/ruta/al/venv`.

## Ficheros

| Fichero | Qué es |
|---|---|
| `Bridge.kt` | `RLPlayer` (el agente como `Player`) y `EnvBridge` (`reset` / `step` para Python) |
| `MlpPolicy.kt` | Ejecuta en Kotlin la red exportada |
| `rl/kittens_env.py` | Entorno Gymnasium sobre `EnvBridge` |
| `rl/train.py` | Entrena, exporta, comprueba la exportación y evalúa |
| `rl/ppo_policy.txt` | Red entrenada que usa el jugador `ppo` |
| `rl/ppo_model.zip` | Modelo completo de PPO (para seguir evaluando; no se sube a git) |

## Cómo funciona

```
MaskablePPO (Python)
    ↕  reset, step, action_masks
KittensEnv  (Python, rl/kittens_env.py)
    ↕  JPype
EnvBridge   (Kotlin)
    ↕  dos SynchronousQueue
RLPlayer    (Kotlin, en el hilo de la partida)
```

- **Episodio**: una partida completa contra 1 a 4 bots elegidos al azar (`random`, `alwaysdraw`, `defensive`, `aggressive`). El agente se sienta en un asiento al azar.
- **Recompensa**: +1 si gana, -1 si pierde, 0 en el resto de pasos.
- **Acciones** (8): 0 robar, 1 Skip, 2 Attack, 3 Shuffle, 4 See the Future, 5 Favor (al rival con más cartas), 6 no hacer Nope, 7 Nope. La máscara deja solo las legales.
- **Observación** (23 números), descrita en `RLPlayer.observe()`: cartas de cada tipo en la mano, tamaño del mazo, jugadores vivos, probabilidad de que la siguiente carta sea un gatito explosivo, turnos pendientes, si vio un gatito arriba con See the Future y, cuando se le pregunta por un Nope, de quién es la acción, si va contra él, si ya está anulada y si es un Attack.
- **Red**: dos capas ocultas de 64 neuronas con `tanh`, tanto para la política como para el valor. Solo se exporta la política.
- **Comprobación**: tras exportar, `train.py` compara la salida de la red en Kotlin con la de PyTorch en 1000 observaciones al azar.

## Limitaciones

- El agente no juega parejas, tríos ni cinco gatos.
- Qué carta dar en un Favor y dónde esconder el gatito tras un Defuse se eligen al azar: no lo aprende.
- No ve los descartes ni cuántas cartas tiene cada rival.
- En los Nope usa el tamaño del mazo y los vivos de su último turno, porque `nopes()` no recibe la partida.
- Si cambian la observación o las acciones, hay que reentrenar (Kotlin avisa si el fichero de pesos no encaja).
