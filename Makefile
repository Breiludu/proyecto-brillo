.PHONY: default run build clean rl train
default: run

KOTLINC = ../kotlin/bin/kotlinc
SRC = ExplodingKittens.kt Players.kt Main.kt Bridge.kt Mlp.kt

run: build
	java -jar ExplodingKittens.jar

build: ExplodingKittens.jar

ExplodingKittens.jar: $(SRC)
	$(KOTLINC) $(SRC) -include-runtime -d ExplodingKittens.jar

# --- Reinforcement learning ---
rl: rl.jar

rl.jar: $(SRC)
	$(KOTLINC) $(SRC) -include-runtime -d rl.jar

train: rl.jar
	python3 entrenar.py entrenar

train-dqn: rl.jar
	python3 dqn.py entrenar

clean:
	rm -fv ./*.jar
