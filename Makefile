.PHONY: default run build clean rl train-setup train-ppo train-dqn
default: run

KOTLINC = ../kotlin/bin/kotlinc
SRC = ExplodingKittens.kt Players.kt Main.kt Bridge.kt Mlp.kt

run: build
	java -jar ExplodingKittens.jar

build: ExplodingKittens.jar

ExplodingKittens.jar: $(SRC)
	$(KOTLINC) $(SRC) -include-runtime -d ExplodingKittens.jar

# --- Reinforcement learning (Python loads rl.jar through JPype) ---
rl: rl.jar

rl.jar: $(SRC)
	$(KOTLINC) $(SRC) -include-runtime -d rl.jar

# Python with the dependencies of requirements.txt. Another one: make train-ppo PY=~/venvs/kittens/bin/python
VENV = .venv
PY ?= $(VENV)/bin/python

train-setup: $(VENV)

$(VENV): requirements.txt
	python3 -m venv $(VENV)
	$(VENV)/bin/pip install -r requirements.txt --extra-index-url https://download.pytorch.org/whl/cpu
	touch $(VENV)

# PPO agent (ppo.py)  -> modelos/ppo_kittens.zip / .bin
train-ppo: rl.jar
	$(PY) ppo.py entrenar

# DQN agent (dqn.py)  -> modelos/dqn_kittens.pt / .bin
train-dqn: rl.jar
	$(PY) dqn.py entrenar

clean:
	rm -fv ./*.jar
