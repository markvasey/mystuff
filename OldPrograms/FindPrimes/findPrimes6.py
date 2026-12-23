#!/usr/bin/env python3
"""High-performance multi-process segmented prime sieve with atomic JSON snapshots.

By default, automatically resumes from the furthest snapshot in ``primes/`` (falling
back to a clean start from 2 if ``primes/`` has no snapshots yet).
"""

from __future__ import annotations

import argparse
import array
import bisect
import datetime
import itertools
import math
import multiprocessing as mp
import os
import pathlib
import signal
import sys
import threading
import time
from typing import Optional, Sequence, Tuple

# Base directory (<repo_root>) resolved relative to this script so running from
# either OldPrograms/ or OldPrograms/FindPrimes/ uses the same primes/ & data/ folders.
SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
BASE_DIR = SCRIPT_DIR.parent
DEFAULT_PRIMES_DIR = BASE_DIR / "primes"
DEFAULT_DATA_DIR = BASE_DIR / "data"

# Precomputed odd-number wheel covering multiples of (3, 5, 7, 11, 13, 17).
# Index k in the wheel represents odd residue (2*k + 1) mod (2 * WHEEL_PERIOD).
WHEEL_PRIMES: Tuple[int, ...] = (3, 5, 7, 11, 13, 17)
WHEEL_PERIOD: int = 3 * 5 * 7 * 11 * 13 * 17  # 255,255 odd slots (= 510,510 integers)
FIRST_NON_WHEEL_PRIME_INDEX: int = 1 + len(WHEEL_PRIMES)  # index 7 -> prime 19

BOOTSTRAP_LIMIT: int = 100_000
DEFAULT_SIEVE_SIZE: int = 10_000_000
DEFAULT_SAVE_INTERVAL: float = 15.0
DEFAULT_KEEP_FILES: int = 25
IO_CHUNK_BYTES: int = 16 * 1024 * 1024
JSON_FORMAT_STEP: int = 200_000

# Per-worker read-only buffers initialized once per process.
_WORKER_MEGA_TEMPLATE: bytes = b""
_WORKER_ZEROS: bytes = b""
_WORKER_HALF_CAPACITY: int = 0


# -------------
# Prime Helpers
# -------------

def check_if_prime(number: int, primes: Optional[Sequence[int]] = None) -> bool:
    """Return True if ``number`` is prime."""
    if number < 2:
        return False
    if number in (2, 3, 5, 7):
        return True
    if (number & 1) == 0 or number % 3 == 0 or number % 5 == 0:
        return False

    limit = math.isqrt(number)
    if primes is not None and len(primes) > 0 and primes[-1] >= limit:
        for p in primes:
            if p > limit:
                break
            if number % p == 0:
                return False
        return True

    # Standalone 6k +/- 1 fallback when a factor table isn't supplied.
    d = 7
    while d <= limit:
        if number % d == 0 or number % (d + 4) == 0:
            return False
        d += 6
    return True


# Backwards-compatible alias matching original function name.
checkIfPrime = check_if_prime


def bootstrap_primes(limit: int = BOOTSTRAP_LIMIT) -> array.array:
    """Return an ``array('Q')`` of all primes <= ``limit`` using a fast odd-only sieve."""
    if limit < 2:
        return array.array("Q")
    if limit == 2:
        return array.array("Q", [2])

    half = (limit // 2) + 1
    sieve = bytearray(b"\x01") * half
    sieve[0] = 0  # 1 is not prime

    max_i = math.isqrt(limit) // 2
    for i in range(1, max_i + 1):
        if sieve[i]:
            p = (i << 1) + 1
            start = (p * p) >> 1
            sieve[start::p] = b"\x00" * (((half - 1 - start) // p) + 1)

    primes = array.array("Q", [2])
    primes.extend(itertools.compress(range(1, (half << 1), 2), sieve))
    return primes


def build_wheel_buffers(max_half_size: int) -> Tuple[bytes, bytes]:
    """Build a tiled odd-wheel lookup buffer and zero-fill buffer for segment sieving."""
    base_tpl = bytearray(b"\x01") * WHEEL_PERIOD
    for wp in WHEEL_PRIMES:
        start = (wp - 1) >> 1
        base_tpl[start::wp] = b"\x00" * (((WHEEL_PERIOD - 1 - start) // wp) + 1)

    needed = max_half_size + WHEEL_PERIOD
    repeats = (needed // WHEEL_PERIOD) + 1
    mega_tpl = bytes((base_tpl * repeats)[:needed])
    zeros = bytes(max_half_size)
    return mega_tpl, zeros


def _init_worker(max_half_size: int, ignore_sigint: bool = True) -> None:
    """Initialize read-only wheel buffers inside a worker process."""
    global _WORKER_MEGA_TEMPLATE, _WORKER_ZEROS, _WORKER_HALF_CAPACITY
    if ignore_sigint:
        signal.signal(signal.SIGINT, signal.SIG_IGN)
    _WORKER_MEGA_TEMPLATE, _WORKER_ZEROS = build_wheel_buffers(max_half_size)
    _WORKER_HALF_CAPACITY = max_half_size


def _sieve_segment_local(
    start_n: int,
    seg_size: int,
    factors: Sequence[int],
    mega_tpl: bytes,
    zeros: bytes,
) -> array.array:
    """Sieve odd numbers in ``[start_n, start_n + seg_size)`` and return discovered primes.

    Requires ``start_n >= 19``, ``start_n`` odd, and ``seg_size`` positive & even.
    """
    half_size = seg_size >> 1
    end_n = start_n + seg_size
    wheel_offset = (start_n >> 1) % WHEEL_PERIOD

    # Single memcpy initialization with multiples of 3, 5, 7, 11, 13, 17 pre-cleared.
    sieve = bytearray(mega_tpl[wheel_offset : wheel_offset + half_size])

    for p in factors:
        first = p * p
        if first < start_n:
            rem = start_n % p
            first = start_n if rem == 0 else start_n + (p - rem)
            if (first & 1) == 0:
                first += p
        start_idx = (first - start_n) >> 1
        if start_idx < half_size:
            count = ((half_size - 1 - start_idx) // p) + 1
            sieve[start_idx:half_size:p] = zeros[:count]

    found = array.array("Q")
    found.extend(itertools.compress(range(start_n, end_n, 2), sieve))
    return found


def _sieve_worker_task(args: Tuple[int, int, bytes]) -> bytes:
    """Multiprocessing worker entry point returning raw ``uint64`` bytes."""
    start_n, seg_size, factors_bytes = args
    half_size = seg_size >> 1
    if half_size > _WORKER_HALF_CAPACITY:
        _init_worker(half_size, ignore_sigint=False)

    factors = array.array("Q")
    factors.frombytes(factors_bytes)
    found = _sieve_segment_local(
        start_n, seg_size, factors, _WORKER_MEGA_TEMPLATE, _WORKER_ZEROS
    )
    return found.tobytes()


# -------------------------
# Snapshot Loading & Saving
# -------------------------

def find_latest_snapshot(primes_dir: pathlib.Path) -> Optional[pathlib.Path]:
    """Return the furthest prime snapshot in ``primes_dir`` (largest size, newest name tie-break)."""
    if not primes_dir.is_dir():
        return None
    candidates = [
        entry
        for entry in primes_dir.iterdir()
        if entry.is_file()
        and entry.name.startswith("primes-")
        and entry.name.endswith(".txt")
    ]
    if not candidates:
        return None
    return max(candidates, key=lambda p: (p.stat().st_size, p.name))


def resolve_input_file(
    arg: str,
    primes_dir: pathlib.Path = DEFAULT_PRIMES_DIR,
    data_dir: pathlib.Path = DEFAULT_DATA_DIR,
) -> pathlib.Path:
    """Resolve a user-supplied snapshot filename across direct path, ``primes/``, and ``data/``."""
    direct = pathlib.Path(arg)
    for candidate in (direct, primes_dir / arg, data_dir / arg):
        if candidate.is_file():
            return candidate.resolve()
    raise FileNotFoundError(
        f"Snapshot '{arg}' not found directly, in '{primes_dir}', or in '{data_dir}'."
    )


def _validate_loaded_primes(primes: array.array, source: pathlib.Path) -> None:
    """Verify monotonicity and primality invariants on a loaded prime table."""
    n = len(primes)
    if n == 0:
        raise ValueError(f"Snapshot '{source}' contains no primes.")

    expected_small = [2, 3, 5, 7]
    prefix_len = min(n, 4)
    if list(primes[:prefix_len]) != expected_small[:prefix_len]:
        raise ValueError(
            f"Snapshot '{source}' has invalid small-prime prefix: {list(primes[:prefix_len])}"
        )

    # Uniformly sample up to ~2,000 positions plus tail elements to reject corrupt files
    # (such as legacy resume runs that recorded even numbers or multiples of 5).
    step = max(1, (n - 4) // 2000)
    prev = primes[3] if n > 4 else primes[0]
    for idx in range(4, n, step):
        val = primes[idx]
        if val <= prev or (val & 1) == 0 or val % 3 == 0 or val % 5 == 0:
            raise ValueError(
                f"Corrupt non-prime or out-of-order value {val} at index {idx} in '{source}'."
            )
        prev = val

    # Explicitly verify primality of the final few entries.
    tail_start = max(0, n - 5)
    for idx in range(tail_start, n):
        if idx > 0 and primes[idx] <= primes[idx - 1]:
            raise ValueError(
                f"Non-increasing prime sequence near end of '{source}' ({primes[idx - 1]} >= {primes[idx]})."
            )
        if not check_if_prime(primes[idx]):
            raise ValueError(
                f"Corrupt composite value {primes[idx]} near end of '{source}'."
            )


def load_primes_snapshot(filepath: pathlib.Path) -> Tuple[array.array, bool]:
    """Stream-load a JSON prime snapshot into ``array('Q')``.

    Automatically repairs legacy snapshots that:
      * omitted ``2`` and ``5`` while including composite ``9`` (``[3, 7, 9, 11, ...]``), or
      * were truncated before writing the closing ``]`` bracket.

    Returns ``(primes_array, is_clean_complete_on_disk)``.
    """
    primes = array.array("Q")
    saw_closing_bracket = False
    had_clean_prefix = False
    first_batch = True

    with open(filepath, "rb") as fh:
        carry = b""
        while True:
            buf = fh.read(IO_CHUNK_BYTES)
            if not buf:
                break
            data = carry + buf
            if first_batch:
                data = data.lstrip()
                if not data.startswith(b"["):
                    raise ValueError(f"Snapshot '{filepath}' does not start with '['.")
                had_clean_prefix = data.startswith(b"[2, 3, 5, 7,")
                data = data[1:]

            last_comma = data.rfind(b",")
            if last_comma == -1:
                carry = data
                continue

            part = data[:last_comma]
            carry = data[last_comma + 1 :]
            nums = [int(tok) for tok in part.split(b",") if tok.strip()]
            if first_batch and nums:
                max_seen = nums[-1]
                if max_seen >= 11:
                    nums = [2, 3, 5, 7] + [x for x in nums if x >= 11]
                else:
                    nums = [p for p in (2, 3, 5, 7) if p <= max_seen]
                first_batch = False
            primes.extend(nums)

        rem = carry.strip()
        if rem.endswith(b"]"):
            saw_closing_bracket = True
            rem = rem[:-1].strip()

        if rem:
            tail_tokens = [tok.strip() for tok in rem.split(b",") if tok.strip()]
            for i, tok in enumerate(tail_tokens):
                is_last_unclosed = (not saw_closing_bracket) and (i == len(tail_tokens) - 1)
                try:
                    val = int(tok)
                except ValueError:
                    if is_last_unclosed:
                        break
                    raise

                if first_batch:
                    # Very small single-chunk snapshot.
                    all_vals = [int(t) for t in tail_tokens if t.isdigit()]
                    if not all_vals:
                        break
                    hi = all_vals[-1]
                    repaired = [p for p in (2, 3, 5, 7) if p <= max(hi, 7 if hi >= 9 else hi)]
                    repaired.extend(x for x in all_vals if x >= 11)
                    if not saw_closing_bracket and repaired:
                        if (len(repaired) >= 2 and repaired[-1] <= repaired[-2]) or not check_if_prime(repaired[-1]):
                            repaired.pop()
                    primes.extend(repaired)
                    first_batch = False
                    break

                if is_last_unclosed:
                    # Drop final token if truncated mid-digits.
                    if (len(primes) > 0 and val <= primes[-1]) or not check_if_prime(val):
                        break
                primes.append(val)

    _validate_loaded_primes(primes, filepath)

    is_clean_on_disk = saw_closing_bracket and had_clean_prefix
    return primes, is_clean_on_disk


def _write_ascii_chunks(fh, numbers: array.array, leading_comma: bool = False) -> None:
    """Write ``numbers`` as comma-separated ASCII integers in memory-bounded chunks."""
    total = len(numbers)
    for idx in range(0, total, JSON_FORMAT_STEP):
        if leading_comma or idx > 0:
            fh.write(b", ")
        chunk = numbers[idx : idx + JSON_FORMAT_STEP]
        fh.write(", ".join(map(str, chunk)).encode("ascii"))


def prune_snapshots(folder: pathlib.Path, keep_files: int = DEFAULT_KEEP_FILES) -> None:
    """Keep at most ``keep_files`` ``primes-*.txt`` files in ``folder``, ignoring subdirectories."""
    if keep_files <= 0 or not folder.is_dir():
        return

    snapshots = [
        entry
        for entry in folder.iterdir()
        if entry.is_file()
        and entry.name.startswith("primes-")
        and entry.name.endswith(".txt")
    ]
    if len(snapshots) <= keep_files:
        return

    # Sort ascending by (size, filename) so smaller/older snapshots are pruned first.
    snapshots.sort(key=lambda p: (p.stat().st_size, p.name))
    to_remove = len(snapshots) - keep_files
    for old_file in snapshots[:to_remove]:
        try:
            old_file.unlink()
        except OSError:
            continue


class SnapshotSaver:
    """Serializes prime snapshots atomically in the background without thread pile-ups.

    Uses kernel zero-copy ``os.sendfile`` from the previous verified snapshot so each
    subsequent save only formats newly discovered primes (``O(delta)`` instead of ``O(N)``).
    """

    def __init__(
        self,
        folder: pathlib.Path,
        keep_files: int = DEFAULT_KEEP_FILES,
        initial_base_file: Optional[pathlib.Path] = None,
        initial_base_count: int = 0,
    ) -> None:
        self.folder = folder
        self.keep_files = keep_files
        self._base_file: Optional[pathlib.Path] = initial_base_file
        self._base_count: int = initial_base_count if initial_base_file is not None else 0
        self._thread: Optional[threading.Thread] = None
        self._lock = threading.Lock()
        self.last_error: Optional[BaseException] = None

    def is_busy(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def wait(self) -> None:
        if self._thread is not None:
            self._thread.join()

    def _next_snapshot_path(self) -> pathlib.Path:
        stamp = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
        candidate = self.folder / f"primes-{stamp}.txt"
        suffix = 1
        while candidate.exists():
            candidate = self.folder / f"primes-{stamp}_{suffix}.txt"
            suffix += 1
        return candidate

    def save_async(self, primes: array.array) -> bool:
        """Start a background snapshot if no save is currently running."""
        if self.is_busy():
            return False

        self.folder.mkdir(parents=True, exist_ok=True)
        total_count = len(primes)

        with self._lock:
            base_file = self._base_file
            base_count = self._base_count

        can_incremental = (
            base_file is not None
            and 0 < base_count <= total_count
            and base_file.is_file()
        )

        # Copy only the needed slice into an independent C buffer before spawning the thread
        # so main-thread primes.extend() reallocations can never race with the writer.
        if can_incremental:
            payload = primes[base_count:total_count]
            full_fallback: Optional[array.array] = None
        else:
            payload = primes[:total_count]
            full_fallback = payload

        self._thread = threading.Thread(
            target=self._write_snapshot_worker,
            args=(payload, total_count, base_file if can_incremental else None, base_count, full_fallback),
            daemon=False,
        )
        self._thread.start()
        return True

    def save_sync(self, primes: array.array) -> Optional[pathlib.Path]:
        """Wait for any in-flight save, then write a final up-to-date snapshot synchronously."""
        self.wait()
        with self._lock:
            if self._base_file is not None and self._base_count == len(primes) and self._base_file.is_file():
                return self._base_file
        self.save_async(primes)
        self.wait()
        with self._lock:
            return self._base_file

    def _write_snapshot_worker(
        self,
        payload: array.array,
        total_count: int,
        base_file: Optional[pathlib.Path],
        base_count: int,
        full_fallback: Optional[array.array],
    ) -> None:
        final_path = self._next_snapshot_path()
        tmp_path = self.folder / f".{final_path.name}.{os.getpid()}.tmp"
        try:
            wrote_incremental = False
            if base_file is not None and base_file.is_file():
                base_size = base_file.stat().st_size
                if base_size >= 2:
                    with open(base_file, "rb") as src_fh:
                        src_fh.seek(base_size - 1)
                        has_closing = src_fh.read(1) == b"]"
                    if has_closing:
                        copy_len = base_size - 1
                        with open(base_file, "rb") as src_fh, open(tmp_path, "wb") as dst_fh:
                            src_fd = src_fh.fileno()
                            dst_fd = dst_fh.fileno()
                            offset = 0
                            while offset < copy_len:
                                sent = os.sendfile(dst_fd, src_fd, offset, copy_len - offset)
                                if sent == 0:
                                    raise OSError("Unexpected EOF during os.sendfile snapshot copy")
                                offset += sent
                            dst_fh.seek(0, os.SEEK_END)
                            if len(payload) > 0:
                                _write_ascii_chunks(dst_fh, payload, leading_comma=True)
                            dst_fh.write(b"]")
                        wrote_incremental = True

            if not wrote_incremental:
                if full_fallback is None:
                    raise OSError(f"Base snapshot '{base_file}' disappeared during incremental save.")
                with open(tmp_path, "wb") as dst_fh:
                    dst_fh.write(b"[")
                    _write_ascii_chunks(dst_fh, full_fallback, leading_comma=False)
                    dst_fh.write(b"]")

            os.replace(tmp_path, final_path)
            with self._lock:
                self._base_file = final_path
                self._base_count = total_count
            prune_snapshots(self.folder, self.keep_files)
        except BaseException as exc:
            self.last_error = exc
            try:
                if tmp_path.exists():
                    tmp_path.unlink()
            except OSError:
                pass


# -------------
# Main Program
# -------------

def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    default_workers = max(1, min(os.cpu_count() or 4, 12))
    parser = argparse.ArgumentParser(
        description="Multi-process segmented prime sieve with automatic snapshot resume."
    )
    parser.add_argument(
        "snapshot",
        nargs="?",
        default=None,
        help=(
            "Optional snapshot filename/path to load (searched directly, in primes/, and in data/), "
            "or 'start' to begin fresh from 2. Omit to auto-resume from latest in primes/."
        ),
    )
    parser.add_argument(
        "--start",
        "--clean",
        action="store_true",
        dest="clean_start",
        help="Start fresh from 2 instead of auto-resuming from primes/.",
    )
    parser.add_argument(
        "--workers",
        type=int,
        default=default_workers,
        help=f"Number of parallel sieve worker processes (default: {default_workers}).",
    )
    parser.add_argument(
        "--sieve-size",
        type=int,
        default=DEFAULT_SIEVE_SIZE,
        help=f"Number range per sieve block (default: {DEFAULT_SIEVE_SIZE:,}).",
    )
    parser.add_argument(
        "--save-interval",
        type=float,
        default=DEFAULT_SAVE_INTERVAL,
        help=f"Minimum seconds between rolling snapshot saves (default: {DEFAULT_SAVE_INTERVAL}).",
    )
    parser.add_argument(
        "--keep-files",
        type=int,
        default=DEFAULT_KEEP_FILES,
        help=f"Maximum primes-*.txt snapshots to retain in primes/ (default: {DEFAULT_KEEP_FILES}).",
    )
    parser.add_argument(
        "--no-save",
        action="store_true",
        help="Disable writing snapshot files to primes/.",
    )
    parser.add_argument(
        "--max-blocks",
        type=int,
        default=None,
        help="Optional number of sieve blocks to process before exiting cleanly.",
    )
    parser.add_argument(
        "--primes-dir",
        type=pathlib.Path,
        default=DEFAULT_PRIMES_DIR,
        help=f"Directory for reading/writing rolling prime snapshots (default: {DEFAULT_PRIMES_DIR}).",
    )
    return parser.parse_args(argv)


def prepare_initial_state(
    args: argparse.Namespace,
) -> Tuple[array.array, int, Optional[pathlib.Path], bool]:
    """Load or bootstrap initial primes and compute the next odd ``test_number``."""
    primes_dir: pathlib.Path = args.primes_dir

    snapshot_path: Optional[pathlib.Path] = None
    if args.clean_start or (args.snapshot and args.snapshot.lower() in ("start", "clean")):
        mode = "start"
    elif args.snapshot:
        snapshot_path = resolve_input_file(args.snapshot, primes_dir=primes_dir)
        mode = "resume"
    else:
        snapshot_path = find_latest_snapshot(primes_dir)
        mode = "resume" if snapshot_path is not None else "start"

    if mode == "start":
        t0 = time.perf_counter()
        primes = bootstrap_primes(BOOTSTRAP_LIMIT)
        test_number = BOOTSTRAP_LIMIT + 1  # 100,001 (odd)
        dt = time.perf_counter() - t0
        print(
            f"{datetime.datetime.now():%Y-%m-%d %H:%M:%S} [start] Bootstrapped {len(primes):,} primes "
            f"up to {test_number - 1:,} in {dt * 1000:.1f} ms (last: {primes[-1]:,})"
        )
        return primes, test_number, None, False

    assert snapshot_path is not None
    print(f"Loading snapshot: {snapshot_path}")
    t0 = time.perf_counter()
    primes, is_clean_on_disk = load_primes_snapshot(snapshot_path)
    dt = time.perf_counter() - t0

    last_prime = primes[-1]
    if last_prime < BOOTSTRAP_LIMIT:
        # Ensure we have base factor primes up to at least 100,000 before parallel batching.
        boot = bootstrap_primes(BOOTSTRAP_LIMIT)
        idx = bisect.bisect_right(boot, last_prime)
        primes.extend(boot[idx:])
        test_number = BOOTSTRAP_LIMIT + 1
        is_clean_on_disk = False
    else:
        # last_prime >= 100,000 is always odd; next odd candidate is last_prime + 2.
        test_number = last_prime + 2

    repair_note = "" if is_clean_on_disk else " (repaired legacy/truncated format in memory)"
    print(
        f"Loaded {len(primes):,} primes in {dt:.2f}s{repair_note}. "
        f"Last prime = {primes[-1]:,}; resuming at {test_number:,}"
    )
    return primes, test_number, (snapshot_path if is_clean_on_disk else None), is_clean_on_disk


def run_sieve(args: argparse.Namespace) -> array.array:
    if args.workers < 1:
        raise ValueError("--workers must be >= 1")
    if args.sieve_size < 100:
        raise ValueError("--sieve-size must be >= 100")

    # Keep segment size even so (odd start + even size) remains odd across all segments.
    sieve_size = args.sieve_size + (args.sieve_size & 1)
    half_size = sieve_size >> 1
    workers = args.workers

    primes, test_number, clean_base_path, is_clean = prepare_initial_state(args)

    saver: Optional[SnapshotSaver] = None
    if not args.no_save:
        saver = SnapshotSaver(
            folder=args.primes_dir,
            keep_files=args.keep_files,
            initial_base_file=clean_base_path if is_clean else None,
            initial_base_count=len(primes) if is_clean else 0,
        )

    pool: Optional[mp.pool.Pool] = None
    local_mega_tpl: bytes = b""
    local_zeros: bytes = b""

    if workers == 1:
        local_mega_tpl, local_zeros = build_wheel_buffers(half_size)
    else:
        pool = mp.Pool(processes=workers, initializer=_init_worker, initargs=(half_size, True))

    blocks_done = 0
    unsaved_new_primes = not is_clean and clean_base_path is None and not args.clean_start
    last_save_time = time.monotonic()

    try:
        while args.max_blocks is None or blocks_done < args.max_blocks:
            t_loop = time.perf_counter()

            batch_blocks = workers
            if args.max_blocks is not None:
                batch_blocks = min(batch_blocks, args.max_blocks - blocks_done)

            # Guarantee factor table covers sqrt(batch_end - 1).
            max_supported_end = primes[-1] * primes[-1]
            if test_number + batch_blocks * sieve_size - 1 > max_supported_end:
                batch_blocks = max(1, (max_supported_end - test_number) // sieve_size)

            batch_span = batch_blocks * sieve_size
            end_test_number = test_number + batch_span
            max_prime_factor = math.isqrt(end_test_number - 1)
            num_prime_factors = bisect.bisect_right(primes, max_prime_factor)

            old_prime_count = len(primes)
            t_sieve_start = time.perf_counter()

            if workers == 1:
                factors = primes[FIRST_NON_WHEEL_PRIME_INDEX:num_prime_factors]
                found = _sieve_segment_local(
                    test_number, sieve_size, factors, local_mega_tpl, local_zeros
                )
                t_sieve = time.perf_counter() - t_sieve_start
                t_merge_start = time.perf_counter()
                primes.extend(found)
                t_merge = time.perf_counter() - t_merge_start
            else:
                assert pool is not None
                factors_bytes = primes[FIRST_NON_WHEEL_PRIME_INDEX:num_prime_factors].tobytes()
                tasks = [
                    (test_number + i * sieve_size, sieve_size, factors_bytes)
                    for i in range(batch_blocks)
                ]
                raw_chunks = pool.map(_sieve_worker_task, tasks)
                t_sieve = time.perf_counter() - t_sieve_start

                t_merge_start = time.perf_counter()
                for chunk in raw_chunks:
                    primes.frombytes(chunk)
                t_merge = time.perf_counter() - t_merge_start

            blocks_done += batch_blocks
            test_number = end_test_number
            new_count = len(primes) - old_prime_count
            if new_count > 0:
                unsaved_new_primes = True

            now_mono = time.monotonic()
            if (
                saver is not None
                and unsaved_new_primes
                and not saver.is_busy()
                and (now_mono - last_save_time >= args.save_interval)
            ):
                if saver.save_async(primes):
                    unsaved_new_primes = False
                    last_save_time = now_mono

            if saver is not None and saver.last_error is not None:
                print(f"Warning: background save error: {saver.last_error}", file=sys.stderr)
                saver.last_error = None

            dt_total = time.perf_counter() - t_loop
            rate_m = (batch_span / dt_total) / 1_000_000 if dt_total > 0 else 0.0
            density = len(primes) / end_test_number
            print(
                f"{datetime.datetime.now():%Y-%m-%d %H:%M:%S} "
                f"workers={batch_blocks}/{workers} "
                f"total={dt_total:.3f}s (sieve={t_sieve:.3f}s merge={t_merge:.3f}s, {rate_m:,.0f}M/s) "
                f"@ {end_test_number:,} found: {len(primes):,} new: {new_count:,} "
                f"density={density:.6f} last: {primes[-1]:,}"
            )

    except KeyboardInterrupt:
        print("\nInterrupted by user — finishing pending snapshot before exit...")
    finally:
        if pool is not None:
            pool.terminate()
            pool.join()
        if saver is not None:
            if unsaved_new_primes:
                saved_path = saver.save_sync(primes)
                if saved_path is not None:
                    print(f"Saved final snapshot ({len(primes):,} primes) to {saved_path}")
            else:
                saver.wait()

    return primes


def main(argv: Optional[Sequence[str]] = None) -> None:
    args = parse_args(argv)
    try:
        run_sieve(args)
    except (FileNotFoundError, ValueError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
