# FindPrimes

Prime-number search and segmented-sieve experiments implemented in **C++**, **Python**, and **Rust**.

## Contents

- **`findPrimes.cpp`** — C++ prime finder searching `11..100,000` by testing divisibility against previously discovered primes up to $\sqrt{n}$ (also includes a standalone `checkPrimeNumber(int)` brute-force helper).
- **`compileRunfindPrimes.sh`** — Shell script that compiles `findPrimes.cpp` with `g++` into `findPrimes.exe` (gitignored) and executes it.
- **`findPrimes6.py`** — Multi-threaded segmented sieve in Python:
  - Bootstraps an initial set of primes via trial division (`generate_primes`), then continuously sieves blocks of `10,000,000` numbers (`sieveSize`) across up to `4` worker threads (`build_sieve_thread_function`).
  - Uses a `[2, 4, 2, 2]` wheel increment in `read_sieve` to skip all even numbers and multiples of `5`.
  - **Clean start:** `python3 findPrimes6.py`
  - **Resume from snapshot:** `python3 findPrimes6.py <filename>` (loads `data/<filename>` as JSON and resumes from the last prime `+ 1`).
  - Spawns a background thread after each block to save a JSON snapshot `primes/primes-YYYYMMDD_HHMMSS.txt` while pruning older snapshots beyond the 25 most recent files.
  - *Note:* Expects `data/` and `primes/` relative to the current working directory (located at `../data/` and `../primes/`, both gitignored).
- **[`find_primes/`](./find_primes/)** — Rust (Cargo) port of the segmented prime sieve.
