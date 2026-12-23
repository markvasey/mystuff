# FindPrimes

Prime-number search and segmented-sieve experiments implemented in **C++**, **Python**, and **Rust**.

## Contents

- **`findPrimes.cpp`** — C++ prime finder searching `11..100,000` by testing divisibility against previously discovered primes up to $\sqrt{n}$ (also includes a standalone `checkPrimeNumber(int)` brute-force helper).
- **`compileRunfindPrimes.sh`** — Shell script that compiles `findPrimes.cpp` with `g++` into `findPrimes.exe` (gitignored) and executes it.
- **`findPrimes.sh`** — Launcher script that locates the latest `primes/primes-*.txt` snapshot and runs `findPrimes6.py` bootstrapped from it (forwarding any extra CLI options such as `--workers` or `--max-blocks`).
- **`findPrimes6.py`** — Multi-process wheel-accelerated segmented sieve in Python:
  - Uses a precomputed `(3, 5, 7, 11, 13, 17)` odd-number wheel template, C-level `bytearray` slice assignment, `itertools.compress` extraction into compact 64-bit `array('Q')` storage, and a persistent `multiprocessing.Pool` across CPU cores.
  - **Auto-resume (default):** `python3 FindPrimes/findPrimes6.py` automatically loads the furthest snapshot in `primes/` (repairing legacy/truncated files on load if needed) and resumes at `last_prime + 2`.
  - **Clean start:** `python3 FindPrimes/findPrimes6.py --start` (or `python3 FindPrimes/findPrimes6.py start`).
  - **Resume specific snapshot:** `python3 FindPrimes/findPrimes6.py <filename>` (searches direct path, `primes/`, and `data/`).
  - Writes atomic rolling JSON snapshots `primes/primes-YYYYMMDD_HHMMSS.txt` using kernel zero-copy `os.sendfile` incremental appends (`O(new primes)`) while retaining the 25 largest/newest snapshots.
- **`test_findPrimes6.py`** — `unittest` suite covering primality checks, wheel-segmented sieving across arbitrary odd offsets, legacy/truncated snapshot recovery, corrupt-file rejection, and incremental atomic snapshot pruning.
- **[`find_primes/`](./find_primes/)** — Rust (Cargo) port of the segmented prime sieve.
