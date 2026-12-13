"""Trains the Exploding Kittens agent with PPO (MaskablePPO), exports it for Kotlin and evaluates it.

    python rl/train.py                    # train, export rl/ppo_policy.txt and evaluate
    python rl/train.py --steps 2000000    # train longer
    python rl/train.py --eval-only        # only evaluate the saved model

MaskablePPO is PPO that only lets the agent pick legal actions (the mask comes from Kotlin).
The trained network is written to rl/ppo_policy.txt, which MlpPolicy.kt reads (player type "ppo").
"""

import argparse
import random
import time

import jpype
import numpy as np
import torch
from sb3_contrib import MaskablePPO
from stable_baselines3.common.callbacks import BaseCallback
from stable_baselines3.common.monitor import Monitor
from stable_baselines3.common.vec_env import DummyVecEnv

from kittens_env import N_ACTIONS, N_OBS, ROOT, KittensEnv, start_jvm

MODEL_PATH = ROOT / "rl" / "ppo_model.zip"
POLICY_PATH = ROOT / "rl" / "ppo_policy.txt"

# Opponents used to evaluate the agent (it always plays one more seat)
EVAL_SETUPS = [
    ["random"],
    ["alwaysdraw"],
    ["defensive"],
    ["aggressive"],
    ["defensive", "aggressive"],
    ["random", "alwaysdraw", "defensive", "aggressive"],
]


class Progress(BaseCallback):
    """Prints the win rate of the last games every `every` steps."""

    def __init__(self, every):
        super().__init__()
        self.every = every
        self.next = every
        self.start = time.time()

    def _on_step(self):
        if self.num_timesteps >= self.next:
            self.next += self.every
            rewards = [ep["r"] for ep in self.model.ep_info_buffer]
            wins = 100 * np.mean([r > 0 for r in rewards]) if rewards else 0
            speed = self.num_timesteps / (time.time() - self.start)
            print(f"{self.num_timesteps:>9} steps | wins in last {len(rewards)} games: {wins:5.1f}% "
                  f"| {speed:,.0f} steps/s", flush=True)
        return True


def train(steps, n_envs, seed):
    random.seed(seed)
    env = DummyVecEnv([lambda: Monitor(KittensEnv()) for _ in range(n_envs)])
    model = MaskablePPO(
        "MlpPolicy", env,
        n_steps=512,            # per env: 512 * n_envs decisions between updates
        batch_size=256,
        n_epochs=10,
        learning_rate=3e-4,
        gamma=0.99,
        ent_coef=0.01,          # keeps exploring for longer
        policy_kwargs=dict(net_arch=dict(pi=[64, 64], vf=[64, 64])),
        seed=seed,
        device="cpu",
        verbose=0,
    )
    print(f"Training PPO for {steps:,} steps with {n_envs} parallel games...", flush=True)
    model.learn(steps, callback=Progress(every=max(steps // 20, 10_000)))
    model.save(MODEL_PATH)
    print(f"Model saved to {MODEL_PATH}")
    return model


def export(model, path=POLICY_PATH):
    """Writes the actor network (the part that picks actions) in the format MlpPolicy.kt reads."""
    policy = model.policy
    layers = []
    modules = list(policy.mlp_extractor.policy_net)
    for i, m in enumerate(modules):
        if isinstance(m, torch.nn.Linear):
            tanh = i + 1 < len(modules) and isinstance(modules[i + 1], torch.nn.Tanh)
            layers.append((m, tanh))
    layers.append((policy.action_net, False))

    with open(path, "w") as f:
        f.write("# Exploding Kittens PPO policy (rl/train.py). Format described in MlpPolicy.kt\n")
        f.write(f"{N_OBS} {N_ACTIONS} {len(layers)}\n")
        for linear, tanh in layers:
            w = linear.weight.detach().cpu().numpy()
            b = linear.bias.detach().cpu().numpy()
            f.write(f"{w.shape[0]} {w.shape[1]} {1 if tanh else 0}\n")
            for row in w:
                f.write(" ".join(f"{x:.8g}" for x in row) + "\n")
            f.write(" ".join(f"{x:.8g}" for x in b) + "\n")
    print(f"Policy exported to {path}")


def check_export(model, path=POLICY_PATH, samples=1000):
    """Compares the scores of the Kotlin network with PyTorch on random observations."""
    start_jvm()
    kotlin = jpype.JClass("MlpPolicy").load(str(path))
    policy = model.policy
    obs = np.random.uniform(0, 5, (samples, N_OBS)).astype(np.float32)
    with torch.no_grad():
        t = torch.as_tensor(obs)
        expected = policy.action_net(policy.mlp_extractor.forward_actor(policy.extract_features(t))).numpy()
    got = np.array([list(kotlin.logits(jpype.JArray(jpype.JFloat)(o.tolist()))) for o in obs])
    diff = np.abs(got - expected).max()
    print(f"Kotlin vs PyTorch: max difference {diff:.2e}")
    assert diff < 1e-3, "The exported network does not match"


def evaluate(choose, rivals, games):
    """Plays `games` games against `rivals` and returns the agent's win rate."""
    env = KittensEnv(rivals=rivals)
    wins = 0
    for _ in range(games):
        obs, _ = env.reset()
        done = False
        while not done:
            obs, reward, done, _, _ = env.step(choose(obs, env.action_masks()))
        wins += reward > 0
    return wins / games


def report(model, games):
    def ppo(obs, mask):
        return int(model.predict(obs, action_masks=mask, deterministic=True)[0])

    def random_legal(obs, mask):
        return int(np.random.choice(np.flatnonzero(mask)))

    print(f"\nWin rate over {games} games per row (the agent plays one more seat):")
    print(f"{'rivals':<45} {'chance':>7} {'random':>7} {'PPO':>7}")
    for rivals in EVAL_SETUPS:
        chance = 1 / (len(rivals) + 1)
        base = evaluate(random_legal, rivals, games)
        win = evaluate(ppo, rivals, games)
        print(f"{', '.join(rivals):<45} {chance:7.1%} {base:7.1%} {win:7.1%}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--steps", type=int, default=1_000_000, help="training decisions (default 1M)")
    parser.add_argument("--envs", type=int, default=8, help="games played in parallel (default 8)")
    parser.add_argument("--seed", type=int, default=0)
    parser.add_argument("--eval-games", type=int, default=1000, help="games per evaluation row")
    parser.add_argument("--eval-only", action="store_true", help="evaluate the saved model, no training")
    args = parser.parse_args()

    if args.eval_only:
        model = MaskablePPO.load(MODEL_PATH, device="cpu")
    else:
        model = train(args.steps, args.envs, args.seed)
        export(model)
        check_export(model)
    report(model, args.eval_games)


if __name__ == "__main__":
    main()
