"""
PPO (Proximal Policy Optimization) para Exploding Kittens, con máscara de acciones legales (MaskablePPO).

Usa el mismo puente que dqn.py (rl.jar vía JPype): las 133 observaciones y las 111 acciones las
define Bridge.kt. La política es un MLP 133 -> 256 -> 256 -> 111 con ReLU que da una puntuación
(logit) por acción; se exporta al mismo formato .bin que el DQN, así que en Kotlin los dos agentes
usan la misma clase (MlpPolicy en Mlp.kt): juega la acción legal con la puntuación más alta.

Diferencia con dqn.py: DQN aprende cuánto vale cada acción (Q) y elige la mejor; PPO aprende
directamente la probabilidad de elegir cada acción y la ajusta poco a poco ("proximal": cada
actualización no puede alejarse mucho de la política anterior).

Uso:
    python ppo.py entrenar --pasos 3000000
    python ppo.py entrenar --continuar                 # retoma el modelo guardado si se cortó
    python ppo.py evaluar  --partidas 2000 --rivales defensive aggressive
    python ppo.py exportar                             # .zip -> .bin que lee Kotlin (MlpPolicy)

Archivos (carpeta modelos/):
    ppo_kittens.zip   modelo de sb3-contrib (el mejor según la evaluación periódica)
    ppo_kittens.bin   la política en el formato binario de Mlp.kt (para el juego / la APK)
"""

import argparse
import os
import time

import jpype
import numpy as np
import torch
import torch.nn as nn
from sb3_contrib import MaskablePPO
from stable_baselines3.common.callbacks import BaseCallback
from stable_baselines3.common.monitor import Monitor
from stable_baselines3.common.vec_env import DummyVecEnv

from dqn import exportar_bin
from entrenar import arrancar_jvm, crear_entorno_clase

AQUI = os.path.dirname(os.path.abspath(__file__))
MODELOS = os.path.join(AQUI, "modelos")
TODOS = ["random", "alwaysdraw", "defensive", "aggressive"]


# ---------------------------------------------------------------- Exportar a Kotlin

class Actor:
    """
    La parte de la red de PPO que elige acciones, como lista de capas lineales (pesos, sesgos).
    Tiene la misma interfaz que QNet.capas_lineales() para reutilizar exportar_bin de dqn.py.
    """

    def __init__(self, model):
        policy = model.policy
        self.capas = [m for m in policy.mlp_extractor.policy_net if isinstance(m, nn.Linear)]
        self.capas.append(policy.action_net)
        activaciones = [m for m in policy.mlp_extractor.policy_net if not isinstance(m, nn.Linear)]
        assert all(isinstance(m, nn.ReLU) for m in activaciones), "Mlp.kt solo sabe aplicar ReLU"

    def capas_lineales(self):
        return [(m.weight.detach().cpu().numpy(), m.bias.detach().cpu().numpy()) for m in self.capas]


def logits_torch(model, obs):
    """Puntuaciones de la política en PyTorch (lo mismo que debe calcular Kotlin)."""
    policy = model.policy
    with torch.no_grad():
        x = policy.extract_features(torch.as_tensor(obs), policy.pi_features_extractor)
        return policy.action_net(policy.mlp_extractor.forward_actor(x)).numpy()


def exportar_y_comprobar(model, base, env):
    """Escribe base.bin y comprueba que Kotlin (MlpPolicy) da las mismas puntuaciones que PyTorch."""
    exportar_bin(Actor(model), base + ".bin")
    arrancar_jvm()
    with open(base + ".bin", "rb") as f:
        datos = np.frombuffer(f.read(), dtype=np.int8)
    kotlin = jpype.JClass("MlpPolicy")(jpype.JArray(jpype.JByte)(datos))

    # Observaciones reales de unas cuantas partidas jugadas al azar
    observaciones = []
    while len(observaciones) < 500:
        obs, _ = env.reset()
        done = False
        while not done:
            observaciones.append(obs)
            obs, _, done, _, _ = env.step(int(np.random.choice(np.flatnonzero(env.action_masks()))))
    obs = np.array(observaciones[:500], dtype=np.float32)

    esperado = logits_torch(model, obs)
    obtenido = np.array([list(kotlin.forward(jpype.JArray(jpype.JFloat)(o.tolist()))) for o in obs])
    diferencia = float(np.abs(obtenido - esperado).max())
    assert diferencia < 1e-3, f"La red exportada no coincide (diferencia {diferencia})"
    return diferencia


# ---------------------------------------------------------------- Evaluación

def evaluar_modelo(model, env, partidas):
    """Juega `partidas` partidas eligiendo siempre la acción más probable. Devuelve % de victorias."""
    victorias = 0
    for _ in range(partidas):
        obs, _ = env.reset()
        done = False
        while not done:
            a, _ = model.predict(obs, action_masks=env.action_masks(), deterministic=True)
            obs, r, done, _, _ = env.step(int(a))
        victorias += r > 0
    return 100.0 * victorias / partidas


class Seguimiento(BaseCallback):
    """Muestra el progreso y, cada `evaluar_cada` pasos, evalúa y guarda el mejor modelo."""

    def __init__(self, args, env_eval, base, inicio=0, mejor=-1.0):
        super().__init__()
        self.args, self.env_eval, self.base = args, env_eval, base
        # `inicio` > 0 al continuar un modelo guardado: los avisos siguen la cuenta desde ahí
        self.inicio = inicio
        self.siguiente_log = (inicio // args.log + 1) * args.log
        self.siguiente_eval = (inicio // args.evaluar_cada + 1) * args.evaluar_cada
        self.mejor = mejor
        self.t0 = time.time()

    def _on_step(self):
        if self.num_timesteps >= self.siguiente_log:
            self.siguiente_log += self.args.log
            r = [ep["r"] for ep in self.model.ep_info_buffer]
            wr = 100.0 * np.mean([x > 0 for x in r]) if r else 0.0
            velocidad = (self.num_timesteps - self.inicio) / (time.time() - self.t0)
            print(f"paso {self.num_timesteps:>9,} | victorias (últimas {len(r)}) {wr:5.1f} % "
                  f"| {velocidad:,.0f} pasos/s", flush=True)
        if self.num_timesteps >= self.siguiente_eval:
            self.siguiente_eval += self.args.evaluar_cada
            self.evaluar_y_guardar()
        return True

    def evaluar_y_guardar(self):
        wr = evaluar_modelo(self.model, self.env_eval, self.args.partidas_eval)
        nuevo = wr > self.mejor
        if nuevo:
            self.mejor = wr
            self.model.save(self.base + ".zip")
            dif = exportar_y_comprobar(self.model, self.base, self.env_eval)
        print(f"  >> evaluación voraz contra {self.args.rivales_eval}: {wr:.1f} %"
              + (f"  (nuevo mejor, guardado; Kotlin = PyTorch ± {dif:.0e})" if nuevo else f"  (mejor: {self.mejor:.1f} %)"),
              flush=True)


# ---------------------------------------------------------------- Comandos

def entrenar(args):
    torch.manual_seed(args.semilla); np.random.seed(args.semilla)
    if args.hilos > 0:
        torch.set_num_threads(args.hilos)
    KittensEnv = crear_entorno_clase()
    n_rivales = (args.min_rivales, args.max_rivales)

    def nuevo_entorno():
        return Monitor(KittensEnv(rivales=args.rivales, n_rivales=n_rivales))

    env = DummyVecEnv([nuevo_entorno for _ in range(args.entornos)])
    env.seed(args.semilla)
    env_eval = KittensEnv(rivales=args.rivales_eval, n_rivales=n_rivales)
    base = os.path.join(MODELOS, args.modelo)
    os.makedirs(MODELOS, exist_ok=True)

    if args.continuar:
        # Sigue desde el último modelo guardado (el mejor hasta ahora) hasta llegar a --pasos en total
        if not os.path.exists(base + ".zip"):
            raise SystemExit(f"No hay modelo que continuar: {base}.zip")
        model = MaskablePPO.load(base + ".zip", env=env, device="cpu")
        inicio = model.num_timesteps
        mejor = evaluar_modelo(model, env_eval, args.partidas_eval)
        print(f"PPO: continúa {base}.zip desde el paso {inicio:,} ({mejor:.1f} % contra "
              f"{args.rivales_eval}) hasta {args.pasos:,}", flush=True)
        seguimiento = Seguimiento(args, env_eval, base, inicio, mejor)
        model.learn(max(0, args.pasos - inicio), callback=seguimiento, reset_num_timesteps=False)
        terminar(model, seguimiento, args, base)
        env.close(); env_eval.close()
        return

    model = MaskablePPO(
        "MlpPolicy", env,
        learning_rate=args.lr,
        n_steps=args.n_steps,           # decisiones por entorno entre actualizaciones
        batch_size=args.lote,
        n_epochs=10,
        gamma=args.gamma,
        ent_coef=args.entropia,         # premio por explorar: evita fijarse demasiado pronto en una jugada
        policy_kwargs=dict(net_arch=dict(pi=[256, 256], vf=[256, 256]), activation_fn=nn.ReLU),
        seed=args.semilla,
        device="cpu",
        verbose=0,
    )
    print(f"PPO: pasos={args.pasos:,}, entornos={args.entornos}, gamma={args.gamma}, "
          f"rivales={args.rivales}", flush=True)

    seguimiento = Seguimiento(args, env_eval, base)
    model.learn(args.pasos, callback=seguimiento)
    terminar(model, seguimiento, args, base)
    env.close(); env_eval.close()


def terminar(model, seguimiento, args, base):
    if seguimiento.siguiente_eval - args.evaluar_cada < model.num_timesteps:
        seguimiento.evaluar_y_guardar()   # evaluación final, si no acaba de hacerse
    print(f"Terminado en {(time.time() - seguimiento.t0) / 60:.1f} min. "
          f"Mejor modelo: {seguimiento.mejor:.1f} % -> {base}.zip / .bin")


def cargar(args):
    return MaskablePPO.load(os.path.join(MODELOS, args.modelo + ".zip"), device="cpu")


def evaluar(args):
    KittensEnv = crear_entorno_clase()
    env = KittensEnv(rivales=args.rivales, n_rivales=(args.min_rivales, args.max_rivales))
    wr = evaluar_modelo(cargar(args), env, args.partidas)
    print(f"PPO: {wr:.1f} % de victorias en {args.partidas} partidas contra {args.rivales} "
          f"({args.min_rivales}-{args.max_rivales} rivales)")
    env.close()


def exportar(args):
    KittensEnv = crear_entorno_clase()
    env = KittensEnv(rivales=args.rivales, n_rivales=(args.min_rivales, args.max_rivales))
    base = os.path.join(MODELOS, args.modelo)
    dif = exportar_y_comprobar(cargar(args), base, env)
    print(f"Exportado {base}.bin (Kotlin = PyTorch ± {dif:.0e})")
    env.close()


# ---------------------------------------------------------------- CLI

def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)

    def comunes(sp, rivales):
        sp.add_argument("--modelo", default="ppo_kittens", help="nombre base dentro de modelos/")
        sp.add_argument("--rivales", nargs="+", default=rivales)
        sp.add_argument("--min-rivales", type=int, default=1)
        sp.add_argument("--max-rivales", type=int, default=4)

    sp = sub.add_parser("entrenar"); comunes(sp, TODOS)
    sp.add_argument("--rivales-eval", nargs="+", default=["defensive", "aggressive"])
    sp.add_argument("--pasos", type=int, default=3_000_000, help="pasos totales (también al continuar)")
    sp.add_argument("--continuar", action="store_true",
                    help="sigue entrenando el modelo guardado (p. ej. si se cortó) hasta --pasos")
    sp.add_argument("--entornos", type=int, default=8, help="partidas jugadas a la vez")
    sp.add_argument("--n-steps", type=int, default=512, help="decisiones por entorno entre actualizaciones")
    sp.add_argument("--lote", type=int, default=512)
    sp.add_argument("--lr", type=float, default=3e-4)
    sp.add_argument("--gamma", type=float, default=0.995)
    sp.add_argument("--entropia", type=float, default=0.01)
    sp.add_argument("--hilos", type=int, default=1, help="hilos de PyTorch (0 = los que elija PyTorch)")
    sp.add_argument("--log", type=int, default=50_000)
    sp.add_argument("--evaluar-cada", type=int, default=250_000)
    sp.add_argument("--partidas-eval", type=int, default=1000)
    sp.add_argument("--semilla", type=int, default=0)
    sp.set_defaults(func=entrenar)

    sp = sub.add_parser("evaluar"); comunes(sp, ["defensive", "aggressive"])
    sp.add_argument("--partidas", type=int, default=2000)
    sp.set_defaults(func=evaluar)

    sp = sub.add_parser("exportar"); comunes(sp, ["defensive", "aggressive"])
    sp.set_defaults(func=exportar)

    args = p.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
