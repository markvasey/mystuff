# FindPrimes

Prime-number search and segmented-sieve implementations across **C++**, **Python**, and **Rust**, culminating in an ultra-fast multi-process **Wheel-30 bit-packed segmented sieve** (`findPrimes6.py`) featuring both an auto-compiled **L1d-cache-blocked C/C++ `ctypes` kernel (`~10B–14B+` integers/sec)** and a **zero-copy pure-Python engine (`~1.4B+` integers/sec)** persisting primes at **~0.74 bytes per prime**.

---

## Contents

- **`findPrimes.cpp`** — C++ prime finder searching `11..100,000` by testing divisibility against previously discovered primes up to $\sqrt{n}$ (also includes a standalone `checkPrimeNumber(int)` brute-force helper).
- **`compileRunfindPrimes.sh`** — Shell script that compiles `findPrimes.cpp` with `g++` into `findPrimes.exe` (gitignored) and executes it.
- **`findPrimes.sh`** — Launcher script for `findPrimes6.py` that automatically resumes from `../primes/primes.w30` (or starts cleanly if no dataset exists yet) while forwarding all CLI flags.
- **`findPrimes6.py`** — Dual-engine (`native-c-l1d` via `ctypes` + `--pure-python` fallback) multi-process Wheel-30 bit-packed segmented prime sieve, transactional appender, and $O(1)$ query/inspection CLI.
- **`test_findPrimes6.py`** — `unittest` suite covering primality checks, bit-for-bit parity between the C++ `ctypes` kernel and pure-Python engine across multi-tile & `12B+` offsets, cross-engine start/resume, $O(1)$ random-access lookups, range/tail queries, uncommitted crash-tail rollback, and metadata reconstruction.
- **[`find_primes/`](./find_primes/)** — Rust (Cargo) port of the earlier segmented prime sieve.

---

## Number Representation: Wheel-30 Bitset Encoding

### Mathematical Basis ($\bmod\ 30$)

The product of the first three primes is $2 \times 3 \times 5 = 30$. Every integer $n \ge 0$ can be written uniquely as:

$$n = 30k + r, \quad k = \lfloor n / 30 \rfloor, \quad r = n \bmod 30 \in \{0, 1, \dots, 29\}$$

Out of the 30 residues in each block $[30k, 30k + 30)$:
- **15** even residues ($\{0, 2, 4, \dots, 28\}$) are divisible by **2**,
- **5** remaining odd residues ($\{3, 9, 15, 21, 27\}$) are divisible by **3**,
- **2** remaining odd residues ($\{5, 25\}$) are divisible by **5**.

By Euler's totient function, $\varphi(30) = 30 \cdot (1 - \frac{1}{2})(1 - \frac{1}{3})(1 - \frac{1}{5}) = 8$. Aside from **$2, 3, 5$ themselves** (treated as implicit wheel primes), **every prime number in existence falls into one of exactly 8 residue classes modulo 30** — fitting cleanly into the **8 bits of a single byte**:

| Bit ($b$) | Mask (Hex) | Mask (Binary) | Residue $r \pmod{30}$ | Odd Index $(r - 1) / 2$ | Represented Integer |
| :---: | :---: | :---: | :---: | :---: | :--- |
| `0` | `0x01` | `00000001` | `+1` | `0` | $30k + 1$ |
| `1` | `0x02` | `00000010` | `+7` | `3` | $30k + 7$ |
| `2` | `0x04` | `00000100` | `+11` | `5` | $30k + 11$ |
| `3` | `0x08` | `00001000` | `+13` | `6` | $30k + 13$ |
| `4` | `0x10` | `00010000` | `+17` | `8` | $30k + 17$ |
| `5` | `0x20` | `00100000` | `+19` | `9` | $30k + 19$ |
| `6` | `0x40` | `01000000` | `+23` | `11` | $30k + 23$ |
| `7` | `0x80` | `10000000` | `+29` | `14` | $30k + 29$ |

A bit value of **`1`** means $30k + r$ is **prime**; **`0`** means **composite** (or `1` at $k = 0, r = 1$).

### Address & Decoding Equations

- **Encoding / $O(1)$ Lookup ($n \to \text{byte}, \text{bit}$):**
  1. If $n < 2 \Rightarrow \text{not prime}$; if $n \in \{2, 3, 5\} \Rightarrow \text{prime}$.
  2. If $(n \bmod 30) \notin \{1, 7, 11, 13, 17, 19, 23, 29\} \Rightarrow \text{not prime}$.
  3. Otherwise read file byte at offset $k = \lfloor n / 30 \rfloor$ and test `(byte & MASK[n % 30]) != 0`.

- **Decoding ($\text{byte offset } k, \text{bit } b \to n$):**
  - Prepend implicit primes $(2, 3, 5)$ when starting from $k = 0$.
  - For each set bit $b \in \{0..7\}$ in byte $k$, emit $n = 30k + \text{RESIDUES}[b]$.

### Concrete First-Bytes Walkthrough

- **Byte `0` ($k = 0$, covering $[0, 30)$) = `0xFE` (`0b11111110`):**
  - Candidate $+1$ (`bit 0`) is the integer `1` (not prime $\to 0$).
  - Candidates $+7, +11, +13, +17, +19, +23, +29$ (`bits 1..7`) are all prime ($\to 1$).
  - Byte `0` is therefore invariantly `0xFE`, which `findPrimes6.py` also verifies as a header sanity check when opening any `.w30` file.
- **Byte `1` ($k = 1$, covering $[30, 60)$) = `0xDF` (`0b11011111`):**
  - Candidates are $31, 37, 41, 43, 47, 49, 53, 59$. Only $49 = 7^2$ ($r = 19$, `bit 5`, `0x20`) is composite (`0`).
- **Byte `2` ($k = 2$, covering $[60, 90)$) = `0xEF` (`0b11101111`):**
  - Candidates are $61, 67, 71, 73, 77, 79, 83, 89$. Only $77 = 7 \times 11$ ($r = 17$, `bit 4`, `0x10`) is composite (`0`).

---

## File Format & Crash-Safe Persistence

Data lives in `<repo_root>/primes/` (gitignored) as two companion files:

### 1. Primary Bitset File: `primes/primes.w30`

- **Layout:** Raw, headerless, contiguous stream of $B$ Wheel-30 bytes.
- **Coverage:** A file of $B$ bytes represents the exact half-open integer interval $[0, 30B)$. Because every sieve segment is sized as an exact multiple of 30 integers ($M$ bytes $= 30M$ integers), new segments simply append sequentially to the end of `primes.w30` with zero framing overhead or delimiters.
- **Storage Efficiency (@ `12.0B` / `541.7M` primes):**

| Format | Bytes per Prime (@ 12B) | Size for `[0, 12B)` | Random Access | In-Place Append |
| :--- | :---: | :---: | :--- | :--- |
| Legacy ASCII JSON (`[2, 3, ...]`) | `~12.2 B` | `~6.30 GiB` | None ($O(N)$ parse) | No (trailing `]` requires rewrite/copy) |
| Raw `uint64` binary | `8.00 B` | `~4.04 GiB` | $O(1)$ by prime index $p_i$ | Yes |
| **Wheel-30 bitset (`primes.w30`)** | **`0.739 B` (`5.9 bits`)** | **`381.55 MiB`** | **$O(1)$ primality check for any $N$** | **Yes ($33.3\text{ MB}$ per $10^9$ integers)** |

### 2. Atomic Checkpoint Metadata: `primes/primes.w30.json`

Small JSON sidecar enabling sub-millisecond (`< 1 ms`) startup without scanning hundreds of megabytes of bitsets on resume:

```json
{
  "format": "wheel30-v1",
  "residues": [1, 7, 11, 13, 17, 19, 23, 29],
  "implicit_primes": [2, 3, 5],
  "byte_length": 400080000,
  "covered_until": 12002400000,
  "prime_count": 541659128,
  "last_prime": 12002399999,
  "updated_at": "2026-12-23T12:42:47"
}
```

### 3. Transactional Commit & Two-Level Crash Recovery

`Wheel30Appender` commits checkpoints using a strict write-ahead ordering:
1. Seek to `committed_bytes` in `primes.w30`, sequentially write newly packed blocks, `flush()`, and call `os.fdatasync(fd)` so bitset data is durable on disk.
2. Write updated metadata to `.primes.w30.json.<pid>.tmp` and publish atomically via POSIX `os.replace()`.

On startup, `open_or_recover_w30()` guarantees consistency even after `SIGKILL` or power loss:
- **Uncommitted tail rollback:** If `primes.w30` grew larger than `meta["byte_length"]` before `primes.w30.json` was atomically replaced, `primes.w30` is truncated cleanly back to `meta["byte_length"]`, resuming from the exact last checkpoint with zero duplication or corruption.
- **Self-describing rebuild:** Because `primes.w30` has a deterministic 1-byte-per-30 layout, if `primes.w30.json` is ever missing or corrupted, `rebuild_w30_metadata()` reconstructs `byte_length`, `covered_until = 30 * byte_length`, `prime_count = 3 + popcount(file)` (via C `int.from_bytes(...).bit_count()`), and `last_prime` (via reverse tail scan) directly from `primes.w30` in `< 0.2s`.

---

## Code Enhancements & Bug Fixes in `findPrimes6.py`

### Bugs Fixed from the Original Implementation

1. **Composite `9` included & primes `2, 5` omitted (`1` printed):**
   - The original bootstrap printed `1`, never stored `2`, hardcoded composite `primes.append(9)`, and deleted `5` from the prime list (`primes.remove(5)`), saving invalid prime arrays `[3, 7, 9, 11, ...]` to disk.
2. **Catastrophic resume misalignment (`testNumber = primes[-1] + 1`):**
   - Original `read_sieve` stepped by `[2, 4, 2, 2]`, which only visits numbers ending in `{1, 3, 7, 9}` when `startTestNumber % 10 == 1`. Resuming at `last_prime + 1` started on an *even* number (e.g., `...9 + 1 = ...0`), shifting every probe onto even numbers and multiples of `5` — and because `2` and `5` were missing from the factor table, composites like `2 * p` and `5 * p` passed the sieve unmarked and corrupted `data/primes.txt`.
   - Fixed by aligning all segments to exact multiples of 30 (`[30k, 30(k + M))`) and indexing the wheel template dynamically via `(start_n >> 1) % WHEEL_PERIOD`.
3. **Broken last-thread factor range (`endRange = len(primes) - startRange`):**
   - The last worker thread was assigned `len(primes) - startRange` instead of `numPrimeFactors`, forcing it to iterate through tens of millions of discovered primes instead of only the few thousand factor primes $\le \sqrt{\text{end}}$.
4. **$O(N)$ linear factor count scan every block:**
   - Replaced `sum(1 for i in primes if i <= maxPrimeFactor)` (which scanned all $20\text{M}+$ primes in Python every block) with $O(\log N)$ `bisect.bisect_right` against a small local factor table.
5. **Unbounded save-thread pile-ups, live-list races, GIL starvation & truncated files:**
   - Previously, every loop iteration spawned a new `threading.Thread` running `json.dump(primes, ...)` on the live mutating `primes` list without waiting for prior saves. Dozens of concurrent 200 MB+ JSON writers piled up, starved `multiprocessing`/main-thread GIL execution, and left 100% of files in `primes/` truncated mid-write on exit.
   - Replaced with single-flight background `Wheel30Appender` flushing pure raw `bytes` via GIL-releasing `FileIO.write()` + `os.fdatasync()`, plus a guaranteed final synchronous flush on `Ctrl+C` (`KeyboardInterrupt`).
6. **Infinite loop & stale-list bug in snapshot pruning:**
   - The old pruning loop failed to update `list_of_files` after `os.remove()` and attempted `os.remove()` on subdirectories such as `primes/old`, catching `IsADirectoryError` (`OSError`) and looping forever. Eliminated completely by switching to a single append-only `primes.w30` dataset.
7. **Brittle CWD-relative paths & missing `__main__` guard:**
   - Paths now resolve relative to ` pathlib.Path(__file__).resolve().parent.parent`, worker processes ignore `SIGINT` so `Ctrl+C` is handled cleanly once by the parent process, and execution is properly guarded by `if __name__ == "__main__":`.

### How Algorithm, Serialisation, and I/O Achieved the ~14,000×+ Speedup

| Stage / Architecture | Throughput (@ ~12B–20B) | Bottleneck Eliminated |
| :--- | :---: | :--- |
| Original `findPrimes6.py` (with factor-range, `O(N)` scan & save-pileup bugs) | `< 1M / sec` | Thread 3 scanning 20M+ primes, `O(N)` factor count scan, 40+ concurrent `json.dump` threads thrashing GIL & disk |
| Bug-fixed Python `while` loops (single/multi-thread) | `~4M / sec` | Correct $\le \sqrt{N}$ factor bound; still bottlenecked by Python bytecode per composite mark & GIL |
| Odd-only 6-prime wheel + C `bytearray` slice assignment + `itertools.compress` | `~205M–245M / sec` *(dropped to `17M/s` during saves)* | Sieve inner loops moved to C; stalled every 15s because parent save thread held GIL for 33s formatting 1.8 GB JSON |
| Parallel worker-side JSON formatting + `os.sendfile` incremental snapshots + `Pool.imap` | `~325M–395M / sec` *(`~275M/s` during saves)* | Eliminated main-process GIL stall & multi-GB RAM retention; capped by `PyLong` allocations, `int → str` base-10 divisions & multi-GB file copies |
| Wheel-30 bit-packed pure-Python (`memoryview` zero-copy + C big-int lane packing + $O(1)$ append) | **`~1,410M–1,470M / sec`** | Zero per-prime `PyLong` allocations, zero `bytes[:count]` slice copies, split branchless modular loop, 16.6× smaller IPC/disk writes |
| **Auto-compiled L1d-tiled 8-lane Wheel-30 C++ `ctypes` kernel (`native-c-l1d`, default)** | **`~10,600M–14,100M / sec`** | **Eliminates Python `for p` loop overhead, sieves directly on packed Wheel-30 bits (skipping `3p` & `5p`) inside `32 KiB` L1d cache tiles** |

#### 1. Sieve Algorithm & CPU Cache Architecture

- **Two Bit-Identical Engines (`native-c-l1d` default + `--pure-python` fallback):**
  - **Auto-compiled L1d-Tiled 8-Lane C++ Kernel (`ctypes`):** On startup, `get_or_compile_native_kernel()` compiles an embedded C++ kernel once with `g++ -O3 -march=native -shared -fPIC` into `__pycache__/w30_kernel_<arch>_<sha256>.so` (gitignored, loaded in `< 0.5 ms` on subsequent runs, falling back automatically to pure Python if no compiler is present).
    - **Direct packed Wheel-30 bit marking (zero `3p`/`5p` writes):** Rather than sieving an intermediate 15-odd-slot buffer, the native kernel sieves **directly on the packed `468.75 KiB` (`14,400,000`-integer) Wheel-30 byte buffer**. Pre-copying a `323,323`-byte (`315.7 KiB`, L2-resident) template pre-clears all multiples of **$2, 3, 5, 7, 11, 13, 17, 19$** at once. For each prime $p \ge 23$, composite multiples $p \cdot (30m + r_a)$ across the 8 coprime lanes $r_a \in \{1,7,11,13,17,19,23,29\}$ step through the byte buffer by exact stride `+p` with a constant bit-clear mask `~(1 << bit_of((p * r_a) % 30))`, cutting memory writes by another **46.7%** versus odd-only sieving (`128-bit` `unsigned __int128` start arithmetic prevents overflow up to $2^{64}-1$).
    - **Two-tier L1d / L2 cache blocking:** Factor primes are split at `TILE = 32,768` bytes (`32 KiB`):
      - *Tier A ($23 \le p \le 32,768$ — at most 3,504 primes, >92% of all writes):* Sweeps `out_buf` one **`32 KiB` L1d-cache tile** at a time, carrying the 8 lane offsets per prime across tiles in a compact stack table so integer divisions `/ p` happen only once per `14.4M`-integer segment while every `out_buf[idx] &= mask` hits the 48 KiB L1d cache.
      - *Tier B ($p > 32,768$):* Performs a single direct pass over the `468.75 KiB` L2-resident `out_buf` (0–14 hits per lane) with zero state-array traffic.
  - **Pure-Python Engine (`--pure-python`, `~1.45B/s`):**
    - Uses C `bytearray` slice assignment (`sieve[start_idx:half_size:p] = mv_zeros[:count]`) over a `1.76 MiB` odd-only buffer (`3,600,000` integers — empirically verified as the exact crossover between Python per-prime loop overhead below `3.6M` and L3→DRAM cache spills above `3.6M`), initialized from a `255,255`-byte (`3 × 5 × 7 × 11 × 13 × 17`) bit-weighted template.
    - **Zero-copy `memoryview` & warm buffer reuse:** Wraps `_WORKER_MEGA_TEMPLATE` and `_WORKER_ZEROS` in `memoryview` (avoiding `10,400+` `PyBytesObject` slice `malloc`/`memcpy` allocations per segment that raw `bytes[:count]` triggers in CPython) and copies in-place into a pre-allocated per-worker `bytearray`.
    - **Unboxed `list[int]` factors & split modular loop:** Stores worker factor primes as `list[int]` (avoiding `PyLongObject` boxing on `array('Q')[i]` lookups) and splits the loop at `bisect_right(factors, isqrt(start_n))` so 99.9% of primes skip `p * p` and branch checks via `d = -start_n % p; start_idx = (d + p if (d & 1) else d) >> 1`.
- **$O(\log N)$ Binary Search & Hybrid P/E-Core Dynamic Scheduling (`Pool.imap`):**
  - Workers pre-bootstrap local factor primes up to `2,000,000` (`~1.2 MB`, covering up to $4 \times 10^{12}$ = **4 trillion**, auto-expanding beyond that) and locate `max_pf` in ~18 steps with `bisect_right`.
  - Dispatching `16–24 × workers` segments per batch via `pool.imap` keeps fast P-cores and slower E-cores continuously saturated without 200 ms end-of-batch barrier drain stalls.

#### 2. Serialisation & In-Memory Data Representation

- **Zero Per-Prime Python Object Allocations or Base-10 String Conversions:**
  - Neither engine ever materialises discovered primes as Python `int` objects (`PyLongObject`) or decimal strings (`int → str`), eliminating ~50M heap allocations and ~550 MB of text formatting per billion integers.
  - **Native C++ kernel:** Operates directly on the final on-disk Wheel-30 bytes in L1d/L2 cache, counting primes via 64-bit hardware `__builtin_popcountll` and locating `last_prime` in $O(1)$ via `__builtin_clz`.
  - **Pure-Python engine:** Pre-populates surviving template slots with their Wheel-30 bit masks (`0x01..0x80`) and packs all 8 residue lanes (`sieve[0::15]` .. `sieve[14::15]`) in C via `int.from_bytes(..., "little")`, 7 C limb-wise `|` operations, `packed_int.bit_count()` (hardware `POPCNT`), `packed_int.bit_length()`, and `packed_int.to_bytes(n_bytes, "little")`.

#### 3. Disk I/O, IPC & Non-Blocking Concurrency

- **Eliminating $O(N^2)$ Snapshot Write Amplification (`O(N)` Rewrites $\to$ True $O(1)$ Append):**
  - JSON lists require a closing `]`, forcing rolling snapshots either to re-serialise all historical primes (`O(N^2)` cumulative I/O) or copy multi-gigabyte base files on every checkpoint.
  - `primes.w30` is a framing-free 1-byte-per-30 stream: every billion integers sieved appends **exact `33.33 MB` once** to the end of `primes.w30` (16.6× smaller than JSON and **zero copying of historical data** — `0..20B` occupies `636.06 MiB` total).
- **Eliminating Main-Process GIL Starvation, Pipe Backpressure & Memory Spikes:**
  - **Minimal task & result IPC:** Task tuples are just 3 integers `(k_start, n_bytes, max_pf)` (~48 bytes), and worker results are compact packed `.w30` byte blocks (`33.33 MB` per billion integers).
  - **128 MiB high-water auto-flush & 100% GIL-releasing I/O:** `Wheel30Appender` automatically flushes whenever `--save-interval` elapses *or* queued output reaches `128 MiB` (bounding RAM even at `10B–14B/sec`), executing only buffered `FileIO.write()` and `os.fdatasync()` inside `Py_BEGIN_ALLOW_THREADS` followed by an atomic ~315-byte `os.replace()` on `primes.w30.json`.
- **Sub-Millisecond Resume & $O(1)$ Random-Access Disk Lookups:**
  - Resuming at 880M+ primes (`20B`) takes **`~3 ms`** (versus >2 minutes of multi-GB JSON text parsing) by reading `primes.w30.json` and verifying byte `0` (`0xFE`) and file length.
  - Querying whether any integer $N$ is prime (`--check N`) executes a single `seek(N // 30)` + 1-byte `read(1)` (`O(1)` disk I/O) without loading the dataset into memory.

---

## CLI Usage & Examples

Run via `./findPrimes.sh` (from `FindPrimes/`) or `python3 FindPrimes/findPrimes6.py` (from anywhere):

```bash
# Resume sieving from primes/primes.w30 continuously until Ctrl+C (<1 ms startup)
./findPrimes.sh

# Clean start from 0 up to an upper bound (e.g. 12 billion)
./findPrimes.sh --start --until 12000000000

# Resume for a fixed number of segments (force pure-Python engine instead of C/ctypes with --pure-python)
./findPrimes.sh --pure-python --workers 14 --max-blocks 224

# Show dataset summary (file size, bytes/prime, covered range, prime count, last prime)
./findPrimes.sh --info

# Instant O(1) primality check via 1-byte file seek
./findPrimes.sh --check 12002399999

# Print the last K primes stored in primes.w30 as JSON
./findPrimes.sh --tail 20

# Export all primes in [START, END] (inclusive) as JSON
./findPrimes.sh --range 1 100

# Run the unit and integration test suite
python3 test_findPrimes6.py -v
```
