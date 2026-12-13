"""
Entrenamiento de agentes de Exploding Kittens usando el motor en Kotlin (rl.jar) vía JPype.

Requisitos:
    pip install jpype1 numpy gymnasium sb3-contrib

Compilar antes el jar (desde esta carpeta):
    ../kotlin/bin/kotlinc ExplodingKittens.kt Players.kt Main.kt Bridge.kt -include-runtime -d rl.jar

Uso:
    python entrenar.py prueba   --partidas 2000                # acciones legales al azar (comprueba el puente)
    python entrenar.py entrenar --pasos 500000 --modelo agente_kittens
    python entrenar.py evaluar  --modelo agente_kittens --partidas 2000 --rivales defensive aggressive
"""

import argparse
import os
import random
from collections import Counter

import jpype
import numpy as np

AQUI = os.path.dirname(os.path.abspath(__file__))
JAR = os.path.join(AQUI, "rl.jar")


def ruta_jvm():
    """
    Devuelve la JVM que usa el comando `java` (la misma con la que se ejecuta el juego).
    JPype por defecto puede elegir otra (p. ej. un JRE 8 antiguo del registro de Windows).
    Si JAVA_HOME está definido, se respeta.
    """
    import glob
    import subprocess

    home = os.environ.get("JAVA_HOME")
    if not home:
        try:
            salida = subprocess.run(["java", "-XshowSettings:properties", "-version"],
                                    capture_output=True, text=True).stderr
            home = next(l.split("=", 1)[1].strip() for l in salida.splitlines() if "java.home =" in l)
        except (OSError, StopIteration):
            return jpype.getDefaultJVMPath()
    for patron in ("bin/server/jvm.dll", "lib/server/libjvm.so", "lib/server/libjvm.dylib", "lib/libjli.dylib"):
        encontrados = glob.glob(os.path.join(home, patron))
        if encontrados:
            return encontrados[0]
    return jpype.getDefaultJVMPath()


def arrancar_jvm():
    """Arranca la JVM una sola vez por proceso y devuelve la clase EnvBridge."""
    if not jpype.isJVMStarted():
        if not os.path.exists(JAR):
            raise FileNotFoundError(f"No encuentro {JAR}. Compílalo primero (ver cabecera del archivo).")
        jpype.startJVM(ruta_jvm(), classpath=[JAR])
    return jpype.JClass("EnvBridge")


# ---------------------------------------------------------------- Entorno Gymnasium

def crear_entorno_clase():
    import gymnasium as gym

    class KittensEnv(gym.Env):
        """
        Entorno de una partida de Exploding Kittens desde el punto de vista del agente.

        rivales: lista de tipos de bot entre los que se eligen los rivales de cada partida.
        n_rivales: (min, max) número de rivales por partida (1..4  =>  2..5 jugadores).
        """

        metadata = {"render_modes": []}

        def __init__(self, rivales=("random",), n_rivales=(1, 4)):
            super().__init__()
            EnvBridge = arrancar_jvm()
            self.rivales = list(rivales)
            self.n_rivales = n_rivales
            self.bridge = EnvBridge([self.rivales[0]])
            self.n_actions = int(self.bridge.nActions())
            obs_size = int(self.bridge.obsSize())
            self.action_space = gym.spaces.Discrete(self.n_actions)
            self.observation_space = gym.spaces.Box(0.0, 10.0, (obs_size,), np.float32)
            self.mask = np.ones(self.n_actions, dtype=bool)

        def _leer(self, s):
            self.mask = np.array(s.mask, dtype=bool)
            info = {"decision": str(self.bridge.decisionName(int(s.decision)))}
            return np.array(s.obs, dtype=np.float32), info

        def reset(self, seed=None, options=None):
            super().reset(seed=seed)
            n = self.np_random.integers(self.n_rivales[0], self.n_rivales[1] + 1)
            elegidos = [self.rivales[i] for i in self.np_random.integers(0, len(self.rivales), n)]
            return self._leer(self.bridge.resetWith(elegidos))

        def step(self, action):
            s = self.bridge.step(int(action))
            obs, info = self._leer(s)
            return obs, float(s.reward), bool(s.done), False, info

        def action_masks(self):  # MaskablePPO busca este nombre
            return self.mask

        def close(self):
            self.bridge.close()

    return KittensEnv


# ---------------------------------------------------------------- Comandos

def prueba(args):
    """Juega partidas eligiendo acciones legales al azar. Sirve para comprobar el puente."""
    KittensEnv = crear_entorno_clase()
    env = KittensEnv(rivales=args.rivales, n_rivales=(args.min_rivales, args.max_rivales))
    victorias, decisiones, acciones = 0, Counter(), Counter()

    for _ in range(args.partidas):
        obs, info = env.reset()
        done = False
        while not done:
            assert obs.shape == env.observation_space.shape
            decisiones[info["decision"]] += 1
            a = random.choice(np.flatnonzero(env.action_masks()))
            acciones[str(env.bridge.actionName(int(a))).split("(")[0]] += 1
            obs, reward, done, _, info = env.step(a)
        victorias += reward > 0

    print(f"Partidas: {args.partidas}  |  victorias del agente al azar: {victorias} "
          f"({100 * victorias / args.partidas:.1f} %)")
    print("Decisiones:", dict(decisiones))
    print("Acciones:  ", dict(acciones))
    env.close()


def entrenar(args):
    from sb3_contrib import MaskablePPO

    KittensEnv = crear_entorno_clase()
    env = KittensEnv(rivales=args.rivales, n_rivales=(args.min_rivales, args.max_rivales))
    if args.continuar and os.path.exists(args.modelo + ".zip"):
        model = MaskablePPO.load(args.modelo, env=env)
    else:
        model = MaskablePPO("MlpPolicy", env, verbose=1, gamma=0.995, ent_coef=0.01)
    model.learn(args.pasos, reset_num_timesteps=not args.continuar)
    model.save(args.modelo)
    print(f"Modelo guardado en {args.modelo}.zip")
    env.close()


def evaluar(args):
    from sb3_contrib import MaskablePPO

    KittensEnv = crear_entorno_clase()
    env = KittensEnv(rivales=args.rivales, n_rivales=(args.min_rivales, args.max_rivales))
    model = MaskablePPO.load(args.modelo)
    victorias = 0
    for _ in range(args.partidas):
        obs, _ = env.reset()
        done = False
        while not done:
            a, _ = model.predict(obs, action_masks=env.action_masks(), deterministic=True)
            obs, reward, done, _, _ = env.step(a)
        victorias += reward > 0
    print(f"Victorias: {victorias}/{args.partidas} ({100 * victorias / args.partidas:.1f} %) "
          f"contra {args.rivales}, {args.min_rivales}-{args.max_rivales} rivales")
    env.close()


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)

    def comunes(sp):
        sp.add_argument("--rivales", nargs="+", default=["random", "alwaysdraw"],
                        help="tipos de bot rivales: random, alwaysdraw, defensive, aggressive")
        sp.add_argument("--min-rivales", type=int, default=1)
        sp.add_argument("--max-rivales", type=int, default=4)

    sp = sub.add_parser("prueba"); comunes(sp)
    sp.add_argument("--partidas", type=int, default=1000)
    sp.set_defaults(func=prueba)

    sp = sub.add_parser("entrenar"); comunes(sp)
    sp.add_argument("--pasos", type=int, default=500_000)
    sp.add_argument("--modelo", default="agente_kittens")
    sp.add_argument("--continuar", action="store_true", help="sigue entrenando un modelo existente")
    sp.set_defaults(func=entrenar)

    sp = sub.add_parser("evaluar"); comunes(sp)
    sp.add_argument("--modelo", default="agente_kittens")
    sp.add_argument("--partidas", type=int, default=1000)
    sp.set_defaults(func=evaluar)

    args = p.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
