# RustScratch

Rust ownership, move semantics, cloning, and reference-borrowing scratchpad from Chapter 4 of *The Rust Programming Language*.

## Contents

- **`Cargo.toml` / `Cargo.lock`** — Zero-dependency Cargo manifest (`name = "scratch"`).
- **`src/main.rs`** — Demonstrates borrowing a `String` via an immutable reference (`calculate_length(&s1)`) so `s1` remains valid for printing afterward, alongside commented-out examples comparing `.clone()` and tuple-return ownership transfer.

## Run

```bash
cargo run
```
