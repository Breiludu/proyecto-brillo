"""Gymnasium environment for Exploding Kittens, backed by the Kotlin game (rl.jar) through JPype.

The rules live only in Kotlin. Bridge.kt seats an RLPlayer in a game against bots and, at every decision,
sends us the observation and the mask of legal actions; we answer with an action number.
"""

import random
from pathlib import Path

import gymnasium as gym
import jpype
import numpy as np

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "rl.jar"

# Must match Bridge.kt
N_OBS = 23
N_ACTIONS = 8
ACTION_NAMES = ["draw", "skip", "attack", "shuffle", "see future", "favor", "no nope", "nope"]

BOTS = ("random", "alwaysdraw", "defensive", "aggressive")


def start_jvm():
    """Starts the JVM with the game (only once per process)."""
    if not jpype.isJVMStarted():
        if not JAR.exists():
            raise FileNotFoundError(f"{JAR} not found: build it with 'make rl'")
        jpype.startJVM(classpath=[str(JAR)])
    return jpype.JClass("EnvBridge")


class KittensEnv(gym.Env):
    """One episode = one full game. Reward +1 if the agent wins, -1 if it loses, 0 otherwise.

    Every game picks between `min_rivals` and `max_rivals` opponents at random from `pool`, so the agent
    learns to play from 2 to 5 players and against different styles. With `rivals` the opponents are
    always exactly those (used to evaluate).
    """

    metadata = {"render_modes": []}

    def __init__(self, pool=BOTS, min_rivals=1, max_rivals=4, rivals=None):
        self.EnvBridge = start_jvm()
        self.pool = list(pool)
        self.min_rivals = min_rivals
        self.max_rivals = max_rivals
        self.fixed_rivals = list(rivals) if rivals else None
        self.observation_space = gym.spaces.Box(0.0, 100.0, (N_OBS,), np.float32)
        self.action_space = gym.spaces.Discrete(N_ACTIONS)
        self.mask = np.ones(N_ACTIONS, dtype=bool)
        self.bridge = None
        self.rivals = []

    def _read(self, step):
        self.mask = np.array(step.mask, dtype=bool)
        return np.array(step.obs, dtype=np.float32)

    def reset(self, seed=None, options=None):
        super().reset(seed=seed)
        if seed is not None:
            random.seed(seed)
        if self.fixed_rivals:
            self.rivals = self.fixed_rivals
        else:
            n = random.randint(self.min_rivals, self.max_rivals)
            self.rivals = [random.choice(self.pool) for _ in range(n)]
        self.bridge = self.EnvBridge(jpype.JArray(jpype.JString)(self.rivals))
        return self._read(self.bridge.reset()), {"rivals": self.rivals}

    def step(self, action):
        s = self.bridge.step(int(action))
        obs = self._read(s)
        return obs, float(s.reward), bool(s.done), False, {"rivals": self.rivals}

    def action_masks(self):  # MaskablePPO looks for this method
        return self.mask
