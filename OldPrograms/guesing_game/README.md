# guesing_game

Interactive CLI number-guessing game from Chapter 2 of *The Rust Programming Language*.

## Contents

- **`Cargo.toml` / `Cargo.lock`** — Cargo configuration depending on `rand` (`0.8.8`).
- **`src/main.rs`** — Generates a random secret integer in `1..=100`, repeatedly prompts the user for a guess on `stdin` (ignoring invalid non-numeric input), prints `"Too small!"` or `"Too big!"`, and exits on `"You win!"`.

## Run

```bash
cargo run
```
