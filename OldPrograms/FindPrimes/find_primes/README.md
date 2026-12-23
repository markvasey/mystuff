# find_primes (Rust)

Rust Cargo port of the segmented prime-number sieve (see [`../findPrimes6.py`](../findPrimes6.py)).

## Contents

- **`Cargo.toml` / `Cargo.lock`** — Rust project manifest declaring the `num-format` crate for locale-formatted number output.
- **`src/main.rs`** — Prime search implementation:
  1. **Bootstrap phase:** Uses trial division up to $\sqrt{n}$ (`check_if_prime`) to collect primes up to `INITIAL_SEARCH_SIZE` (`100,000`) and prints elapsed milliseconds.
  2. **Segmented sieve loop:** Removes `2` and `5` from the factor list and repeatedly sieves windows of `SIEVE_SIZE` (`100,000,000`) bytes (`build_sieve`), reading back candidates with `[2, 4, 2, 2]` wheel increments (`read_sieve`) so multiples of `2` and `5` are skipped automatically.

## Notes

- `src/main.rs` is a work-in-progress snapshot: line 2 has `//use utils::num_format::{Buffer, Locale};` commented out while line 67 calls `.to_formatted_string(&Locale::en)` (requires `use num_format::{Locale, ToFormattedString};` to compile).
