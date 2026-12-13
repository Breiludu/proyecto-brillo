.PHONY: default run build clean rl train-setup train
default: run

# Every Kotlin source (the game, the bots and the PPO agent)
KT = ExplodingKittens.kt Players.kt Main.kt Bridge.kt MlpPolicy.kt

run: build
	java -jar ExplodingKittens.jar

build: ExplodingKittens.jar

ExplodingKittens.jar: $(KT)
	../kotlin/bin/kotlinc $(KT) -include-runtime -d ExplodingKittens.jar

# --- Same game, loaded from Python (JPype) to train the PPO agent ---
rl: rl.jar

rl.jar: ExplodingKittens.jar
	cp ExplodingKittens.jar rl.jar

# --- PPO agent (see rl/README.md) ---
# VENV can point to another virtual environment: make train VENV=~/venvs/kittens
VENV ?= rl/.venv

train-setup: $(VENV)

$(VENV): rl/requirements.txt
	python3 -m venv $(VENV)
	$(VENV)/bin/pip install -r rl/requirements.txt --extra-index-url https://download.pytorch.org/whl/cpu
	touch $(VENV)

train: rl.jar $(VENV)
	$(VENV)/bin/python rl/train.py

clean:
	rm -fv ./*.jar
