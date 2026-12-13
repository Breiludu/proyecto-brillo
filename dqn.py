"""
Deep Q-Learning para Exploding Kittens (Double DQN con máscara de acciones legales).

Usa el mismo puente que entrenar.py (rl.jar vía JPype): la observación (133 números) y las
111 acciones las define Bridge.kt. La red es un MLP 133 -> 256 -> 256 -> 111 que da un valor Q
por acción; solo se consideran las acciones legales (máscara) tanto al elegir como al calcular
el objetivo de Bellman.

Mejoras sobre el DQN clásico: Double DQN, arquitectura dueling (se funde en una capa al exportar)
y retornos de n pasos (la recompensa solo llega al final de la partida).

Uso:
    python dqn.py entrenar    --pasos 3000000
    python dqn.py evaluar     --partidas 2000 --rivales defensive aggressive
    python dqn.py diagnostico --partidas 1000          # cuenta jugadas claramente malas
    python dqn.py exportar                             # .pt -> .bin que lee Kotlin (MlpPolicy)

Archivos (carpeta modelos/):
    dqn_kittens.pt   pesos de PyTorch (el mejor según la evaluación periódica)
    dqn_kittens.bin  los mismos pesos en el formato binario de Mlp.kt (para el juego / la APK)
"""

import argparse
import copy
import os
import random
import struct
import time
from collections import deque

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

from entrenar import crear_entorno_clase

AQUI = os.path.dirname(os.path.abspath(__file__))
MODELOS = os.path.join(AQUI, "modelos")
NEG = -1e9


# ---------------------------------------------------------------- Red Q

class QNet(nn.Module):
    """
    MLP con capas ocultas ReLU y una cabeza final que da Q(s, a) para cada acción.

    dueling=True separa la cabeza en valor del estado V(s) y ventaja A(s, a):
        Q = V + A - media(A)
    Como ambas cabezas son lineales sobre la última capa oculta, Q sigue siendo una capa lineal
    y al exportar se funden en una sola: Kotlin (Mlp.kt) no necesita saber nada del dueling.
    """

    def __init__(self, n_obs, n_act, ocultas=(256, 256), dueling=False):
        super().__init__()
        capas, prev = [], n_obs
        for h in ocultas:
            capas += [nn.Linear(prev, h), nn.ReLU()]
            prev = h
        self.net = nn.Sequential(*capas)
        self.dueling = dueling
        if dueling:
            self.v = nn.Linear(prev, 1)
            self.a = nn.Linear(prev, n_act)
        else:
            self.q = nn.Linear(prev, n_act)

    def forward(self, x):
        h = self.net(x)
        if self.dueling:
            a = self.a(h)
            return self.v(h) + a - a.mean(-1, keepdim=True)
        return self.q(h)

    def capas_lineales(self):
        """Lista de (W, b) en numpy equivalente a la red, con la cabeza ya fundida."""
        capas = [(m.weight.detach().cpu().numpy(), m.bias.detach().cpu().numpy())
                 for m in self.net if isinstance(m, nn.Linear)]
        if self.dueling:
            wa, ba = self.a.weight.detach().cpu().numpy(), self.a.bias.detach().cpu().numpy()
            wv, bv = self.v.weight.detach().cpu().numpy(), self.v.bias.detach().cpu().numpy()
            w = wa - wa.mean(0, keepdims=True) + wv
            b = ba - ba.mean() + bv
        else:
            w, b = self.q.weight.detach().cpu().numpy(), self.q.bias.detach().cpu().numpy()
        capas.append((w, b))
        return capas


def argmax_legal(q, mask):
    """argmax de Q solo entre las acciones legales."""
    return torch.where(mask, q, torch.full_like(q, NEG)).argmax(-1)


# ---------------------------------------------------------------- Memoria de repetición

class Replay:
    """
    Memoria de transiciones de n pasos:  (s_t, a_t, R, s_{t+k}, máscara_{t+k}, fin, gamma^k)
    con R = r_t + gamma r_{t+1} + ... + gamma^{k-1} r_{t+k-1}  (k = n, o menos si acaba la partida).
    Con recompensa solo al final, n > 1 hace que el resultado llegue antes a las jugadas que lo causaron.
    """

    def __init__(self, capacidad, n_obs, n_act, n_pasos, gamma):
        self.cap, self.i, self.n = capacidad, 0, 0
        self.n_pasos, self.gamma = n_pasos, gamma
        self.obs = np.zeros((capacidad, n_obs), np.float32)
        self.obs2 = np.zeros((capacidad, n_obs), np.float32)
        self.mask2 = np.zeros((capacidad, n_act), bool)
        self.act = np.zeros(capacidad, np.int64)
        self.rew = np.zeros(capacidad, np.float32)
        self.done = np.zeros(capacidad, np.float32)
        self.disc = np.zeros(capacidad, np.float32)
        self.pendientes = deque()

    def _guardar(self, o, a, r, o2, m2, d, disc):
        i = self.i
        self.obs[i], self.act[i], self.rew[i] = o, a, r
        self.obs2[i], self.mask2[i], self.done[i], self.disc[i] = o2, m2, d, disc
        self.i = (i + 1) % self.cap
        self.n = min(self.n + 1, self.cap)

    def _emitir_primera(self, o2, m2, d):
        o, a, _ = self.pendientes[0]
        R = sum(r * self.gamma ** k for k, (_, _, r) in enumerate(self.pendientes))
        self._guardar(o, a, R, o2, m2, d, self.gamma ** len(self.pendientes))
        self.pendientes.popleft()

    def add(self, o, a, r, o2, m2, d):
        self.pendientes.append((o, a, r))
        if d:
            while self.pendientes:
                self._emitir_primera(o2, m2, 1.0)
        elif len(self.pendientes) == self.n_pasos:
            self._emitir_primera(o2, m2, 0.0)

    def sample(self, k):
        idx = np.random.randint(0, self.n, k)
        t = torch.from_numpy
        return (t(self.obs[idx]), t(self.act[idx]), t(self.rew[idx]),
                t(self.obs2[idx]), t(self.mask2[idx]), t(self.done[idx]), t(self.disc[idx]))


# ---------------------------------------------------------------- Evaluación

def evaluar_red(qnet, env, partidas):
    """Juega `partidas` partidas en modo voraz (sin exploración). Devuelve % de victorias."""
    victorias = 0
    qnet.eval()
    with torch.no_grad():
        for _ in range(partidas):
            obs, _ = env.reset()
            done = False
            while not done:
                q = qnet(torch.from_numpy(obs).unsqueeze(0))[0]
                a = int(argmax_legal(q, torch.from_numpy(env.action_masks())))
                obs, r, done, _, _ = env.step(a)
            victorias += r > 0
    qnet.train()
    return 100.0 * victorias / partidas


# ---------------------------------------------------------------- Exportar a Kotlin

def exportar_bin(qnet, ruta):
    """
    Formato (little-endian):  b"EKQN", int32 versión=1, int32 n_capas,
    por capa: int32 salidas, int32 entradas, pesos float32 [salidas x entradas], sesgos float32 [salidas].
    ReLU entre capas, ninguna en la última. Lo lee MlpPolicy en Mlp.kt.
    """
    capas = qnet.capas_lineales()
    with open(ruta, "wb") as f:
        f.write(b"EKQN")
        f.write(struct.pack("<ii", 1, len(capas)))
        for w, b in capas:
            w = np.ascontiguousarray(w, dtype="<f4")
            b = np.ascontiguousarray(b, dtype="<f4")
            f.write(struct.pack("<ii", w.shape[0], w.shape[1]))
            f.write(w.tobytes(order="C"))
            f.write(b.tobytes())


def guardar(qnet, base):
    os.makedirs(os.path.dirname(base), exist_ok=True)
    torch.save(qnet.state_dict(), base + ".pt")
    exportar_bin(qnet, base + ".bin")


def cargar(base):
    sd = torch.load(base + ".pt", weights_only=True)
    ocultas_w = [v for k, v in sd.items() if k.startswith("net.") and k.endswith("weight")]
    if "q.weight" not in sd and "a.weight" not in sd:
        # Formato antiguo (v1): la última capa lineal de `net` es la cabeza Q
        ultima = max(int(k.split(".")[1]) for k in sd if k.startswith("net."))
        sd = {(k.replace(f"net.{ultima}.", "q.") if k.startswith(f"net.{ultima}.") else k): v
              for k, v in sd.items()}
        ocultas_w = ocultas_w[:-1]
    dueling = "a.weight" in sd
    n_act = (sd["a.weight"] if dueling else sd["q.weight"]).shape[0]
    q = QNet(ocultas_w[0].shape[1], n_act, tuple(w.shape[0] for w in ocultas_w), dueling)
    q.load_state_dict(sd)
    return q


# ---------------------------------------------------------------- Entrenamiento

def entrenar(args):
    torch.manual_seed(args.semilla); np.random.seed(args.semilla); random.seed(args.semilla)
    if args.hilos > 0:
        torch.set_num_threads(args.hilos)
    KittensEnv = crear_entorno_clase()
    env = KittensEnv(rivales=args.rivales, n_rivales=(args.min_rivales, args.max_rivales))
    env_eval = KittensEnv(rivales=args.rivales_eval, n_rivales=(args.min_rivales, args.max_rivales))
    n_obs, n_act = int(env.observation_space.shape[0]), int(env.action_space.n)

    q = QNet(n_obs, n_act, dueling=not args.sin_dueling)
    objetivo = copy.deepcopy(q)
    opt = torch.optim.Adam(q.parameters(), lr=args.lr)
    memoria = Replay(args.memoria, n_obs, n_act, args.n_pasos, args.gamma)
    print(f"DQN: dueling={q.dueling}, n_pasos={args.n_pasos}, gamma={args.gamma}, "
          f"pasos={args.pasos:,}, rivales={args.rivales}", flush=True)

    obs, _ = env.reset()
    mask = env.action_masks()
    resultados = deque(maxlen=1000)
    perdidas = deque(maxlen=1000)
    mejor = -1.0
    t0 = time.time()
    base = os.path.join(MODELOS, args.modelo)

    for paso in range(1, args.pasos + 1):
        # Exploración epsilon-greedy (solo entre acciones legales)
        frac = min(1.0, paso / (args.exploracion * args.pasos))
        eps = args.eps_ini + frac * (args.eps_fin - args.eps_ini)
        if random.random() < eps:
            a = int(random.choice(np.flatnonzero(mask)))
        else:
            with torch.no_grad():
                qv = q(torch.from_numpy(obs).unsqueeze(0))[0]
                a = int(argmax_legal(qv, torch.from_numpy(mask)))

        obs2, r, done, _, _ = env.step(a)
        mask2 = env.action_masks()
        memoria.add(obs, a, r, obs2, mask2, float(done))

        if done:
            resultados.append(r > 0)
            obs, _ = env.reset()
            mask = env.action_masks()
        else:
            obs, mask = obs2, mask2

        # Aprendizaje (Double DQN)
        if paso >= args.inicio and paso % args.cada == 0:
            o, ac, rw, o2, m2, d, disc = memoria.sample(args.lote)
            q_sa = q(o).gather(1, ac.unsqueeze(1)).squeeze(1)
            with torch.no_grad():
                a2 = argmax_legal(q(o2), m2)                              # elige la red online
                q2 = objetivo(o2).gather(1, a2.unsqueeze(1)).squeeze(1)   # valora la red objetivo
                y = rw + disc * (1.0 - d) * q2                            # disc = gamma^n
            loss = F.smooth_l1_loss(q_sa, y)
            opt.zero_grad()
            loss.backward()
            nn.utils.clip_grad_norm_(q.parameters(), 10.0)
            opt.step()
            perdidas.append(loss.item())

        if paso % args.sincronizar == 0:
            objetivo.load_state_dict(q.state_dict())

        if paso % args.log == 0:
            wr = 100.0 * np.mean(resultados) if resultados else 0.0
            pl = np.mean(perdidas) if perdidas else 0.0
            print(f"paso {paso:>9,} | eps {eps:.3f} | victorias (últimas 1000, con exploración) {wr:5.1f} % "
                  f"| pérdida {pl:.4f} | {paso / (time.time() - t0):,.0f} pasos/s", flush=True)

        if paso % args.evaluar_cada == 0 or paso == args.pasos:
            wr = evaluar_red(q, env_eval, args.partidas_eval)
            nuevo = wr > mejor
            if nuevo:
                mejor = wr
                guardar(q, base)
            print(f"  >> evaluación voraz contra {args.rivales_eval}: {wr:.1f} %"
                  f"{'  (nuevo mejor, guardado)' if nuevo else f'  (mejor: {mejor:.1f} %)'}", flush=True)

    print(f"Terminado en {(time.time() - t0) / 60:.1f} min. Mejor modelo: {mejor:.1f} % -> {base}.pt / .bin")
    env.close(); env_eval.close()


def evaluar(args):
    KittensEnv = crear_entorno_clase()
    env = KittensEnv(rivales=args.rivales, n_rivales=(args.min_rivales, args.max_rivales))
    q = cargar(os.path.join(MODELOS, args.modelo))
    wr = evaluar_red(q, env, args.partidas)
    print(f"DQN: {wr:.1f} % de victorias en {args.partidas} partidas contra {args.rivales} "
          f"({args.min_rivales}-{args.max_rivales} rivales)")
    env.close()


# ---------------------------------------------------------------- Diagnóstico de jugadas

# Índices de la observación (ver Obs en Bridge.kt) y de las acciones (Acts)
EK, DEFUSE, ATTACK_C, SKIP_C, FAVOR_C, SHUFFLE_C, STF_C, NOPE_C = range(8)
O_DEC, O_HAND, O_FUT, O_ACTOR, O_NOPED = 0, 5, 53, 97, 119
A_DRAW, A_SKIP, A_ATTACK, A_SHUFFLE, A_STF = range(5)
A_NOPE, A_GIVE_DEFUSE = 79, 80   # Acts.NOPE y Acts.GIVE + 0 (PICKABLE[0] = Defuse)


def errores_jugada(obs, mask, a):
    """Devuelve la lista de 'errores evidentes' que comete la acción a en el estado obs."""
    dec = int(np.argmax(obs[O_DEC:O_DEC + 5]))
    fut = obs[O_FUT:O_FUT + 14]
    arriba_conocida = fut[13] == 0
    arriba_gatito = fut[EK] == 1
    e = []
    if dec == 0:  # ACT
        if a == A_STF and arriba_conocida:
            e.append("See the Future con la carta de arriba ya conocida")
        if a == A_SHUFFLE and arriba_conocida and not arriba_gatito:
            e.append("Shuffle sabiendo que arriba no hay gatito")
        if a == A_SKIP and arriba_conocida and not arriba_gatito:
            e.append("Skip sabiendo que arriba no hay gatito")
        if a == A_DRAW and arriba_gatito and (mask[A_SKIP] or mask[A_ATTACK] or mask[A_SHUFFLE]):
            e.append("Roba sabiendo que hay gatito y pudiendo esquivarlo")
    elif dec == 1:  # NOPE
        yo_actuo = obs[O_ACTOR] == 1
        anulada = obs[O_NOPED] == 1
        if a == A_NOPE and yo_actuo and not anulada:
            e.append("Nope a su propia acción")
    elif dec == 2:  # FAVOR
        if a == A_GIVE_DEFUSE and mask.sum() > 1:
            e.append("Entrega un Defuse pudiendo dar otra carta")
    return e


def diagnostico(args):
    from collections import Counter
    KittensEnv = crear_entorno_clase()
    env = KittensEnv(rivales=args.rivales, n_rivales=(args.min_rivales, args.max_rivales))
    q = cargar(os.path.join(MODELOS, args.modelo))
    errores, oportunidades, acciones, victorias = Counter(), Counter(), Counter(), 0
    with torch.no_grad():
        for _ in range(args.partidas):
            obs, _ = env.reset()
            done = False
            while not done:
                mask = env.action_masks()
                qv = q(torch.from_numpy(obs).unsqueeze(0))[0]
                a = int(argmax_legal(qv, torch.from_numpy(mask)))
                for err in errores_jugada(obs, mask, a):
                    errores[err] += 1
                dec = int(np.argmax(obs[:5]))
                oportunidades[dec] += 1
                acciones[str(env.bridge.actionName(a)).split("(")[0]] += 1
                obs, r, done, _, _ = env.step(a)
            victorias += r > 0
    print(f"Modelo {args.modelo}: {100 * victorias / args.partidas:.1f} % de victorias en {args.partidas} partidas "
          f"contra {args.rivales}")
    print(f"Decisiones tomadas: {sum(oportunidades.values())}")
    print("Errores evidentes:")
    for k, v in errores.most_common():
        print(f"  {v:6d}  {k}")
    if not errores:
        print("  ninguno")
    print("Acciones más usadas:", dict(acciones.most_common()))
    env.close()


def exportar(args):
    base = os.path.join(MODELOS, args.modelo)
    exportar_bin(cargar(base), base + ".bin")
    print(f"Exportado {base}.bin")


# ---------------------------------------------------------------- CLI

def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    todos = ["random", "alwaysdraw", "defensive", "aggressive"]

    def comunes(sp, rivales):
        sp.add_argument("--modelo", default="dqn_kittens", help="nombre base dentro de modelos/")
        sp.add_argument("--rivales", nargs="+", default=rivales)
        sp.add_argument("--min-rivales", type=int, default=1)
        sp.add_argument("--max-rivales", type=int, default=4)

    sp = sub.add_parser("entrenar"); comunes(sp, todos)
    sp.add_argument("--rivales-eval", nargs="+", default=["defensive", "aggressive"])
    sp.add_argument("--pasos", type=int, default=3_000_000)
    sp.add_argument("--lr", type=float, default=1e-4)
    sp.add_argument("--gamma", type=float, default=0.99)
    sp.add_argument("--n-pasos", type=int, default=5, help="retornos de n pasos (1 = DQN clásico)")
    sp.add_argument("--sin-dueling", action="store_true", help="red Q simple en vez de dueling")
    sp.add_argument("--hilos", type=int, default=1, help="hilos de PyTorch (0 = los que elija PyTorch)")
    sp.add_argument("--lote", type=int, default=256)
    sp.add_argument("--memoria", type=int, default=300_000)
    sp.add_argument("--inicio", type=int, default=20_000, help="pasos antes de empezar a aprender")
    sp.add_argument("--cada", type=int, default=4, help="un paso de gradiente cada N pasos de juego")
    sp.add_argument("--sincronizar", type=int, default=5_000, help="copiar la red objetivo cada N pasos")
    sp.add_argument("--eps-ini", type=float, default=1.0)
    sp.add_argument("--eps-fin", type=float, default=0.02)
    sp.add_argument("--exploracion", type=float, default=0.25, help="fracción de pasos en que eps baja")
    sp.add_argument("--log", type=int, default=25_000)
    sp.add_argument("--evaluar-cada", type=int, default=100_000)
    sp.add_argument("--partidas-eval", type=int, default=1000)
    sp.add_argument("--semilla", type=int, default=0)
    sp.set_defaults(func=entrenar)

    sp = sub.add_parser("evaluar"); comunes(sp, ["defensive", "aggressive"])
    sp.add_argument("--partidas", type=int, default=2000)
    sp.set_defaults(func=evaluar)

    sp = sub.add_parser("diagnostico", help="cuenta jugadas claramente malas"); comunes(sp, ["defensive", "aggressive"])
    sp.add_argument("--partidas", type=int, default=1000)
    sp.set_defaults(func=diagnostico)

    sp = sub.add_parser("exportar"); comunes(sp, todos)
    sp.set_defaults(func=exportar)

    args = p.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
