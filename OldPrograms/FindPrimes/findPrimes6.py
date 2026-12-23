#!/usr/bin/env python3
"""Ultra-fast multi-process Wheel-30 bit-packed segmented prime sieve.

Features two 100% bit-compatible execution engines producing ``primes/primes.w30``:
  1. Auto-compiled L1d-cache-blocked native C/C++ kernel via stdlib ``ctypes`` (~10B–15B/s),
     sieving directly on packed Wheel-30 bits in 32 KiB L1d tiles.
  2. Zero-copy ``memoryview`` + C big-int bitwise-packed pure-Python fallback (~1.45B/s),
     selectable explicitly with ``--pure-python`` or used automatically if no C++ compiler
     is installed.
"""

from __future__ import annotations

import argparse
import array
import bisect
import ctypes
import datetime
import hashlib
import itertools
import json
import math
import multiprocessing as mp
import os
import pathlib
import platform
import shutil
import signal
import subprocess
import sys
import threading
import time
from typing import Iterator, List, Optional, Sequence, Tuple

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
BASE_DIR = SCRIPT_DIR.parent
DEFAULT_PRIMES_DIR = BASE_DIR / "primes"
DEFAULT_W30_FILENAME = "primes.w30"

# Wheel-30 bit layout: 1 byte per 30 integers [30*k, 30*(k+1)).
# Primes 2, 3, 5 are implicit; every prime > 5 has p % 30 in WHEEL30_RESIDUES.
IMPLICIT_PRIMES: Tuple[int, ...] = (2, 3, 5)
WHEEL30_RESIDUES: Tuple[int, ...] = (1, 7, 11, 13, 17, 19, 23, 29)
RESIDUE_TO_BIT: dict[int, int] = {r: (1 << i) for i, r in enumerate(WHEEL30_RESIDUES)}
ODD_OFFSET_TO_BIT: dict[int, int] = {
    (r - 1) >> 1: (1 << i) for i, r in enumerate(WHEEL30_RESIDUES)
}
WHEEL30_BYTE0: int = 0xFE

# Pure-Python odd-wheel template covering multiples of (3, 5, 7, 11, 13, 17).
TEMPLATE_WHEEL_PRIMES: Tuple[int, ...] = (3, 5, 7, 11, 13, 17)
WHEEL_PERIOD: int = 3 * 5 * 7 * 11 * 13 * 17  # 255,255 odd slots (= 510,510 integers)
FIRST_NON_WHEEL_PRIME_INDEX: int = 1 + len(TEMPLATE_WHEEL_PRIMES)  # index 7 -> prime 19

# Optimal cache-tuned segment sizes for each engine:
PURE_PY_DEFAULT_SIEVE_SIZE: int = 3_600_000   # 1.76 MiB odd-sieve buffer (L2/L3 sweet spot)
NATIVE_DEFAULT_SIEVE_SIZE: int = 14_400_000   # 468.75 KiB L2 output buffer tiled in 32 KiB L1d blocks
WORKER_INITIAL_FACTOR_LIMIT: int = 2_000_000  # Covers sieving up to 4 trillion (4e12)
DEFAULT_SAVE_INTERVAL: float = 10.0
FLUSH_HIGH_WATER_BYTES: int = 128 * 1024 * 1024  # Auto-flush queued bytes at 128 MiB to bound RAM
IO_CHUNK_BYTES: int = 16 * 1024 * 1024

# Embedded L1d-cache-blocked 8-lane Wheel-30 C++ kernel (compiled once into __pycache__/).
W30_NATIVE_KERNEL_CPP: str = r"""
#include <stdint.h>
#include <stddef.h>
#include <string.h>

static const uint32_t W30_RES[8] = {1, 7, 11, 13, 17, 19, 23, 29};
static const uint32_t TPL_PERIOD = 7u * 11u * 13u * 17u * 19u; // 323,323 bytes (315.7 KiB in L2)
static uint8_t G_TPL[7u * 11u * 13u * 17u * 19u];
static uint8_t G_RES_TO_BIT[30];
static int G_INIT = 0;

extern "C" void w30_init(void) {
    if (G_INIT) return;
    memset(G_RES_TO_BIT, 0xFF, sizeof(G_RES_TO_BIT));
    for (int i = 0; i < 8; ++i) {
        G_RES_TO_BIT[W30_RES[i]] = (uint8_t)i;
    }
    memset(G_TPL, 0xFF, sizeof(G_TPL));
    const uint32_t tpl_primes[5] = {7, 11, 13, 17, 19};
    for (int pi = 0; pi < 5; ++pi) {
        uint32_t p = tpl_primes[pi];
        for (int a = 0; a < 8; ++a) {
            uint64_t prod = (uint64_t)p * (uint64_t)W30_RES[a];
            uint32_t idx = (uint32_t)(prod / 30u) % TPL_PERIOD;
            uint8_t mask = (uint8_t)~(1u << G_RES_TO_BIT[prod % 30u]);
            while (idx < TPL_PERIOD) {
                G_TPL[idx] &= mask;
                idx += p;
            }
        }
    }
    G_INIT = 1;
}

extern "C" void w30_sieve_segment(
    uint64_t k_start,
    uint64_t n_bytes,
    const uint64_t* factors,
    size_t num_factors,
    uint8_t* out_buf,
    uint64_t* out_count,
    uint64_t* out_last_prime
) {
    if (!G_INIT) w30_init();

    // 1. Initialize output buffer from L2-resident 5-prime (7,11,13,17,19) Wheel-30 template.
    uint64_t copied = 0;
    uint32_t tpl_off = (uint32_t)(k_start % TPL_PERIOD);
    while (copied < n_bytes) {
        uint64_t chunk = TPL_PERIOD - tpl_off;
        if (chunk > n_bytes - copied) chunk = n_bytes - copied;
        memcpy(out_buf + copied, G_TPL + tpl_off, (size_t)chunk);
        copied += chunk;
        tpl_off = 0;
    }
    if (k_start == 0 && n_bytes > 0) {
        // In [0, 30): 1 is non-prime (bit 0 = 0), while 7,11,13,17,19,23,29 are prime (0xFE).
        out_buf[0] = 0xFEu;
    }

    // 2. Two-tier cache blocking:
    //    - Tier A (23 <= p <= 32,768; at most 3,504 primes): 32 KiB L1d-cache tiled sweep
    //      carrying per-lane byte offsets across tiles without repeating divisions.
    //    - Tier B (p > 32,768): single L2-resident pass over out_buf (0..14 hits per lane).
    const uint64_t TILE = 32768ULL;
    const size_t start_i = 8; // prime 23 is at index 8 in [2,3,5,7,11,13,17,19,23,...]
    size_t split_i = start_i;
    while (split_i < num_factors && factors[split_i] <= TILE) {
        ++split_i;
    }

    const uint64_t start_val = 30ULL * k_start;
    const size_t n_small = (split_i > start_i) ? (split_i - start_i) : 0;

    uint64_t small_idx[3600 * 8];
    uint8_t small_mask[3600 * 8];

    for (size_t si = 0; si < n_small; ++si) {
        uint64_t p = factors[start_i + si];
        uint64_t min_q = (start_val + p - 1ULL) / p;
        if (min_q < p) min_q = p;
        uint64_t base_m = min_q / 30ULL;
        uint32_t rem30 = (uint32_t)(min_q % 30ULL);
        for (int a = 0; a < 8; ++a) {
            uint32_t ra = W30_RES[a];
            uint64_t q = 30ULL * (base_m + (ra < rem30 ? 1ULL : 0ULL)) + ra;
            unsigned __int128 prod = (unsigned __int128)p * (unsigned __int128)q;
            uint64_t b_idx = (uint64_t)(prod / 30u) - k_start;
            small_idx[si * 8 + a] = (b_idx < n_bytes) ? b_idx : n_bytes;
            small_mask[si * 8 + a] = (uint8_t)~(1u << G_RES_TO_BIT[(uint32_t)(prod % 30u)]);
        }
    }

    for (uint64_t t_base = 0; t_base < n_bytes; t_base += TILE) {
        uint64_t t_end = (t_base + TILE < n_bytes) ? (t_base + TILE) : n_bytes;
        for (size_t si = 0; si < n_small; ++si) {
            uint64_t p = factors[start_i + si];
            uint64_t* idx_ptr = &small_idx[si * 8];
            const uint8_t* m_ptr = &small_mask[si * 8];
            for (int a = 0; a < 8; ++a) {
                uint64_t idx = idx_ptr[a];
                uint8_t mask = m_ptr[a];
                while (idx < t_end) {
                    out_buf[idx] &= mask;
                    idx += p;
                }
                idx_ptr[a] = idx;
            }
        }
    }

    for (size_t li = split_i; li < num_factors; ++li) {
        uint64_t p = factors[li];
        uint64_t min_q = (start_val + p - 1ULL) / p;
        if (min_q < p) min_q = p;
        uint64_t base_m = min_q / 30ULL;
        uint32_t rem30 = (uint32_t)(min_q % 30ULL);
        for (int a = 0; a < 8; ++a) {
            uint32_t ra = W30_RES[a];
            uint64_t q = 30ULL * (base_m + (ra < rem30 ? 1ULL : 0ULL)) + ra;
            unsigned __int128 prod = (unsigned __int128)p * (unsigned __int128)q;
            uint64_t idx = (uint64_t)(prod / 30u) - k_start;
            if (idx < n_bytes) {
                uint8_t mask = (uint8_t)~(1u << G_RES_TO_BIT[(uint32_t)(prod % 30u)]);
                do {
                    out_buf[idx] &= mask;
                    idx += p;
                } while (idx < n_bytes);
            }
        }
    }

    // 3. Hardware 64-bit POPCNT & O(1) trailing last_prime extraction.
    uint64_t cnt = 0;
    size_t n_words = (size_t)(n_bytes >> 3);
    for (size_t w = 0; w < n_words; ++w) {
        uint64_t word;
        memcpy(&word, out_buf + (w << 3), sizeof(uint64_t));
        cnt += (uint64_t)__builtin_popcountll(word);
    }
    for (size_t bi = n_words << 3; bi < (size_t)n_bytes; ++bi) {
        cnt += (uint64_t)__builtin_popcount((unsigned int)out_buf[bi]);
    }

    uint64_t last_p = (k_start == 0) ? 5ULL : 0ULL;
    if (cnt > 0) {
        for (uint64_t bi = n_bytes; bi > 0; --bi) {
            uint8_t v = out_buf[bi - 1];
            if (v != 0) {
                int top_bit = 31 - __builtin_clz((unsigned int)v);
                last_p = 30ULL * (k_start + bi - 1ULL) + W30_RES[top_bit];
                break;
            }
        }
    }
    *out_count = cnt;
    *out_last_prime = last_p;
}
"""

# Per-worker state initialized once per worker process.
_WORKER_MEGA_TEMPLATE: bytes = b""
_WORKER_ZEROS: bytes = b""
_WORKER_MV_TEMPLATE: Optional[memoryview] = None
_WORKER_MV_ZEROS: Optional[memoryview] = None
_WORKER_SIEVE_BUF: bytearray = bytearray()
_WORKER_HALF_CAPACITY: int = 0

_WORKER_FACTORS_ARR: array.array = array.array("Q")
_WORKER_FACTORS_LIST: List[int] = []
_WORKER_FACTOR_LIMIT: int = 0

_WORKER_NATIVE_LIB: Optional[ctypes.CDLL] = None
_WORKER_FACTORS_CTYPES: Optional[ctypes.Array] = None
_WORKER_NATIVE_OUTBUF: Optional[ctypes.Array] = None


# -------------------------
# Native Kernel Compilation
# -------------------------

def get_or_compile_native_kernel() -> Optional[pathlib.Path]:
    """Compile the embedded C++ Wheel-30 kernel into ``__pycache__/`` if a compiler exists."""
    compiler = shutil.which("g++") or shutil.which("c++")
    if compiler is None:
        return None

    cache_dir = SCRIPT_DIR / "__pycache__"
    cache_dir.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256(W30_NATIVE_KERNEL_CPP.encode("utf-8")).hexdigest()[:12]
    arch = platform.machine()
    so_path = cache_dir / f"w30_kernel_{arch}_{digest}.so"
    if so_path.is_file():
        return so_path

    pid = os.getpid()
    tmp_cpp = cache_dir / f".w30_kernel_{pid}.cpp"
    tmp_so = cache_dir / f".w30_kernel_{pid}.so"
    try:
        tmp_cpp.write_text(W30_NATIVE_KERNEL_CPP, encoding="utf-8")
        cmd = [compiler, "-O3", "-march=native", "-shared", "-fPIC", str(tmp_cpp), "-o", str(tmp_so)]
        res = subprocess.run(cmd, capture_output=True, text=True, check=False)
        if res.returncode != 0:
            # Retry without -march=native for portable toolchains
            cmd = [compiler, "-O3", "-shared", "-fPIC", str(tmp_cpp), "-o", str(tmp_so)]
            res = subprocess.run(cmd, capture_output=True, text=True, check=False)
            if res.returncode != 0:
                return None
        os.replace(tmp_so, so_path)
        return so_path
    except OSError:
        return None
    finally:
        for p in (tmp_cpp, tmp_so):
            try:
                if p.exists():
                    p.unlink()
            except OSError:
                pass


def load_native_cdll(so_path: pathlib.Path) -> ctypes.CDLL:
    lib = ctypes.CDLL(str(so_path))
    lib.w30_init.argtypes = []
    lib.w30_init.restype = None
    lib.w30_sieve_segment.argtypes = [
        ctypes.c_uint64,
        ctypes.c_uint64,
        ctypes.POINTER(ctypes.c_uint64),
        ctypes.c_size_t,
        ctypes.POINTER(ctypes.c_uint8),
        ctypes.POINTER(ctypes.c_uint64),
        ctypes.POINTER(ctypes.c_uint64),
    ]
    lib.w30_sieve_segment.restype = None
    lib.w30_init()
    return lib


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

    d = 7
    while d <= limit:
        if number % d == 0 or number % (d + 4) == 0:
            return False
        d += 6
    return True


checkIfPrime = check_if_prime


def bootstrap_primes(limit: int = 100_000) -> array.array:
    """Return an ``array('Q')`` of all primes <= ``limit`` using an odd-only sieve."""
    if limit < 2:
        return array.array("Q")
    if limit == 2:
        return array.array("Q", [2])

    half = (limit // 2) + 1
    sieve = bytearray(b"\x01") * half
    sieve[0] = 0

    max_i = math.isqrt(limit) // 2
    for i in range(1, max_i + 1):
        if sieve[i]:
            p = (i << 1) + 1
            start = (p * p) >> 1
            sieve[start::p] = b"\x00" * (((half - 1 - start) // p) + 1)

    primes = array.array("Q", [2])
    primes.extend(itertools.compress(range(1, (half << 1), 2), sieve))
    return primes


def build_weighted_wheel_buffers(max_half_size: int) -> Tuple[bytes, bytes]:
    """Build a tiled odd-wheel template pre-populated with Wheel-30 bit weights (0x01..0x80)."""
    base_tpl = bytearray(WHEEL_PERIOD)
    for k in range(WHEEL_PERIOD):
        bit = ODD_OFFSET_TO_BIT.get(k % 15, 0)
        if bit:
            base_tpl[k] = bit

    for wp in (7, 11, 13, 17):
        start = (wp - 1) >> 1
        base_tpl[start::wp] = b"\x00" * (((WHEEL_PERIOD - 1 - start) // wp) + 1)

    needed = max_half_size + WHEEL_PERIOD
    repeats = (needed // WHEEL_PERIOD) + 1
    mega_tpl = bytes((base_tpl * repeats)[:needed])
    zeros = bytes(max_half_size)
    return mega_tpl, zeros


def _ensure_worker_factors(required_max_pf: int) -> None:
    global _WORKER_FACTORS_ARR, _WORKER_FACTORS_LIST, _WORKER_FACTORS_CTYPES, _WORKER_FACTOR_LIMIT
    if required_max_pf > _WORKER_FACTOR_LIMIT:
        new_limit = max(WORKER_INITIAL_FACTOR_LIMIT, required_max_pf * 2)
        _WORKER_FACTORS_ARR = bootstrap_primes(new_limit)
        _WORKER_FACTORS_LIST = list(_WORKER_FACTORS_ARR)
        _WORKER_FACTORS_CTYPES = (ctypes.c_uint64 * len(_WORKER_FACTORS_ARR)).from_buffer(
            _WORKER_FACTORS_ARR
        )
        _WORKER_FACTOR_LIMIT = new_limit


def _init_worker(
    n_bytes_per_seg: int,
    initial_factor_limit: int = WORKER_INITIAL_FACTOR_LIMIT,
    so_path_str: Optional[str] = None,
    ignore_sigint: bool = True,
) -> None:
    global _WORKER_MEGA_TEMPLATE, _WORKER_ZEROS, _WORKER_MV_TEMPLATE, _WORKER_MV_ZEROS
    global _WORKER_SIEVE_BUF, _WORKER_HALF_CAPACITY, _WORKER_NATIVE_LIB, _WORKER_NATIVE_OUTBUF
    if ignore_sigint:
        signal.signal(signal.SIGINT, signal.SIG_IGN)

    _ensure_worker_factors(initial_factor_limit)
    if so_path_str is not None:
        _WORKER_NATIVE_LIB = load_native_cdll(pathlib.Path(so_path_str))
        _WORKER_NATIVE_OUTBUF = (ctypes.c_uint8 * n_bytes_per_seg)()
    else:
        max_half_size = 15 * n_bytes_per_seg
        _WORKER_MEGA_TEMPLATE, _WORKER_ZEROS = build_weighted_wheel_buffers(max_half_size)
        _WORKER_MV_TEMPLATE = memoryview(_WORKER_MEGA_TEMPLATE)
        _WORKER_MV_ZEROS = memoryview(_WORKER_ZEROS)
        _WORKER_SIEVE_BUF = bytearray(max_half_size)
        _WORKER_HALF_CAPACITY = max_half_size


def sieve_wheel30_blocks_python(
    k_start: int,
    n_bytes: int,
    factors: Sequence[int],
    start_factor_idx: int,
    end_factor_idx: int,
    mega_tpl: bytes | memoryview,
    zeros: bytes | memoryview,
    sieve_buf: Optional[bytearray] = None,
) -> Tuple[int, int, bytes]:
    """Pure-Python Wheel-30 segment sieve using zero-copy memoryviews & split modular loops."""
    start_n = 30 * k_start + 1
    neg_start_n = -start_n
    half_size = 15 * n_bytes
    wheel_offset = (start_n >> 1) % WHEEL_PERIOD

    mv_tpl = mega_tpl if isinstance(mega_tpl, memoryview) else memoryview(mega_tpl)
    mv_zeros = zeros if isinstance(zeros, memoryview) else memoryview(zeros)

    if sieve_buf is not None and len(sieve_buf) == half_size:
        sieve = sieve_buf
        sieve[:] = mv_tpl[wheel_offset : wheel_offset + half_size]
    else:
        sieve = bytearray(mv_tpl[wheel_offset : wheel_offset + half_size])

    if k_start == 0:
        sieve[0] = 0
        for small_p in (7, 11, 13, 17):
            idx_p = (small_p - 1) >> 1
            if idx_p < half_size:
                sieve[idx_p] = ODD_OFFSET_TO_BIT[idx_p]

    # Split at isqrt(start_n) so 99.9% of factor primes execute without p*p or branch checks.
    split_idx = min(
        end_factor_idx,
        max(start_factor_idx, bisect.bisect_right(factors, math.isqrt(start_n))),
    )

    for idx in range(start_factor_idx, split_idx):
        p = factors[idx]
        d = neg_start_n % p
        start_idx = (d + p if (d & 1) else d) >> 1
        if start_idx < half_size:
            count = ((half_size - 1 - start_idx) // p) + 1
            if count == 1:
                sieve[start_idx] = 0
            else:
                sieve[start_idx:half_size:p] = mv_zeros[:count]

    for idx in range(split_idx, end_factor_idx):
        p = factors[idx]
        start_idx = (p * p - start_n) >> 1
        if start_idx < half_size:
            count = ((half_size - 1 - start_idx) // p) + 1
            if count == 1:
                sieve[start_idx] = 0
            else:
                sieve[start_idx:half_size:p] = mv_zeros[:count]

    from_bytes = int.from_bytes
    packed_int = (
        from_bytes(sieve[0::15], "little")
        | from_bytes(sieve[3::15], "little")
        | from_bytes(sieve[5::15], "little")
        | from_bytes(sieve[6::15], "little")
        | from_bytes(sieve[8::15], "little")
        | from_bytes(sieve[9::15], "little")
        | from_bytes(sieve[11::15], "little")
        | from_bytes(sieve[14::15], "little")
    )

    prime_count = packed_int.bit_count()
    if prime_count > 0:
        top_bit = packed_int.bit_length() - 1
        last_prime = 30 * (k_start + (top_bit >> 3)) + WHEEL30_RESIDUES[top_bit & 7]
    else:
        last_prime = 5 if k_start == 0 else 0

    return prime_count, last_prime, packed_int.to_bytes(n_bytes, "little")


# Backwards-compatible alias for direct unit-test calls.
sieve_wheel30_blocks = sieve_wheel30_blocks_python


def sieve_wheel30_blocks_native(
    lib: ctypes.CDLL,
    k_start: int,
    n_bytes: int,
    factors_ctypes: ctypes.Array,
    num_pf: int,
    out_buf: Optional[ctypes.Array] = None,
) -> Tuple[int, int, bytes]:
    """Native L1d-cache-blocked C++ Wheel-30 segment sieve via ``ctypes``."""
    if out_buf is None or len(out_buf) < n_bytes:
        out_buf = (ctypes.c_uint8 * n_bytes)()
    c_cnt = ctypes.c_uint64()
    c_last = ctypes.c_uint64()
    lib.w30_sieve_segment(
        k_start,
        n_bytes,
        factors_ctypes,
        num_pf,
        out_buf,
        ctypes.byref(c_cnt),
        ctypes.byref(c_last),
    )
    return c_cnt.value, c_last.value, ctypes.string_at(out_buf, n_bytes)


def _sieve_worker_w30(args: Tuple[int, int, int]) -> Tuple[int, int, bytes]:
    """Multiprocessing worker entry point supporting both native C++ and pure-Python engines."""
    global _WORKER_NATIVE_OUTBUF
    k_start, n_bytes, max_pf = args
    _ensure_worker_factors(max_pf)

    if _WORKER_NATIVE_LIB is not None:
        assert _WORKER_FACTORS_CTYPES is not None
        if _WORKER_NATIVE_OUTBUF is None or len(_WORKER_NATIVE_OUTBUF) < n_bytes:
            _WORKER_NATIVE_OUTBUF = (ctypes.c_uint8 * n_bytes)()
        num_pf = bisect.bisect_right(_WORKER_FACTORS_LIST, max_pf)
        return sieve_wheel30_blocks_native(
            _WORKER_NATIVE_LIB,
            k_start,
            n_bytes,
            _WORKER_FACTORS_CTYPES,
            num_pf,
            _WORKER_NATIVE_OUTBUF,
        )

    half_size = 15 * n_bytes
    if half_size > _WORKER_HALF_CAPACITY:
        _init_worker(n_bytes, max_pf, so_path_str=None, ignore_sigint=False)
    assert _WORKER_MV_TEMPLATE is not None and _WORKER_MV_ZEROS is not None

    num_pf = bisect.bisect_right(_WORKER_FACTORS_LIST, max_pf)
    return sieve_wheel30_blocks_python(
        k_start,
        n_bytes,
        _WORKER_FACTORS_LIST,
        FIRST_NON_WHEEL_PRIME_INDEX,
        num_pf,
        _WORKER_MV_TEMPLATE,
        _WORKER_MV_ZEROS,
        _WORKER_SIEVE_BUF if len(_WORKER_SIEVE_BUF) == half_size else None,
    )


# -------------------------------------
# Wheel-30 Decoding, Query & Validation
# -------------------------------------

def unpack_wheel30_bytes(
    data: bytes, k_start: int = 0, min_n: int = 0, max_n: Optional[int] = None
) -> List[int]:
    """Decode Wheel-30 bytes starting at 30-block ``k_start`` into sorted prime integers."""
    result: List[int] = []
    if k_start == 0:
        for p in IMPLICIT_PRIMES:
            if p >= min_n and (max_n is None or p <= max_n):
                result.append(p)

    for bi, byte_val in enumerate(data):
        if byte_val == 0:
            continue
        base30 = 30 * (k_start + bi)
        if max_n is not None and base30 + 1 > max_n:
            break
        for bit_i, r in enumerate(WHEEL30_RESIDUES):
            if byte_val & (1 << bit_i):
                val = base30 + r
                if val >= min_n and (max_n is None or val <= max_n):
                    result.append(val)
    return result


def iter_primes_in_range(
    w30_path: pathlib.Path, start_n: int, end_n: int
) -> Iterator[int]:
    """Yield all primes in ``[start_n, end_n]`` (inclusive) from a ``.w30`` bitset file."""
    if end_n < 2 or end_n < start_n:
        return

    file_size = w30_path.stat().st_size
    covered_until = 30 * file_size
    if start_n >= covered_until:
        raise ValueError(
            f"Range start {start_n:,} exceeds file coverage ({covered_until:,})."
        )
    clamped_end = min(end_n, covered_until - 1)

    k_first = max(0, start_n // 30)
    k_last = clamped_end // 30
    total_bytes = k_last - k_first + 1
    if total_bytes <= 0:
        return

    chunk_cap = 1024 * 1024
    with open(w30_path, "rb") as fh:
        fh.seek(k_first)
        k_cur = k_first
        remaining = total_bytes
        while remaining > 0:
            buf = fh.read(min(chunk_cap, remaining))
            if not buf:
                break
            lo = start_n if k_cur == k_first else 0
            hi = clamped_end if (k_cur + len(buf) - 1) == k_last else None
            yield from unpack_wheel30_bytes(buf, k_start=k_cur, min_n=lo, max_n=hi)
            k_cur += len(buf)
            remaining -= len(buf)


def lookup_prime_in_w30(w30_path: pathlib.Path, number: int) -> bool:
    """Instant O(1) primality check for ``number`` via 1-byte seek into ``w30_path``."""
    if number < 2:
        return False
    if number in IMPLICIT_PRIMES:
        return True
    bit_mask = RESIDUE_TO_BIT.get(number % 30, 0)
    if bit_mask == 0:
        return False

    byte_offset = number // 30
    file_size = w30_path.stat().st_size
    if byte_offset >= file_size:
        raise ValueError(
            f"{number:,} is beyond '{w30_path}' coverage (< {30 * file_size:,})."
        )

    with open(w30_path, "rb") as fh:
        fh.seek(byte_offset)
        b = fh.read(1)
    return bool(b and (b[0] & bit_mask))


def tail_primes_from_w30(w30_path: pathlib.Path, count: int) -> List[int]:
    """Return the last ``count`` primes stored in ``w30_path``."""
    if count <= 0:
        return []
    file_size = w30_path.stat().st_size
    if file_size == 0:
        return []

    collected: List[int] = []
    step = max(4096, count * 4)
    pos = file_size
    with open(w30_path, "rb") as fh:
        while pos > 0 and len(collected) < count:
            read_start = max(0, pos - step)
            fh.seek(read_start)
            buf = fh.read(pos - read_start)
            chunk_primes = unpack_wheel30_bytes(buf, k_start=read_start)
            collected = chunk_primes + collected
            pos = read_start
            step *= 2
    return collected[-count:]


# ------------------------------------
# Metadata & Transactional Persistence
# ------------------------------------

def meta_path_for(w30_path: pathlib.Path) -> pathlib.Path:
    return w30_path.with_name(w30_path.name + ".json")


def write_w30_metadata(
    w30_path: pathlib.Path, byte_length: int, prime_count: int, last_prime: int
) -> None:
    meta_path = meta_path_for(w30_path)
    tmp_path = meta_path.with_name(f".{meta_path.name}.{os.getpid()}.tmp")
    payload = {
        "format": "wheel30-v1",
        "residues": list(WHEEL30_RESIDUES),
        "implicit_primes": list(IMPLICIT_PRIMES),
        "byte_length": byte_length,
        "covered_until": 30 * byte_length,
        "prime_count": prime_count,
        "last_prime": last_prime,
        "updated_at": datetime.datetime.now().isoformat(timespec="seconds"),
    }
    tmp_path.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp_path, meta_path)


def rebuild_w30_metadata(w30_path: pathlib.Path) -> Tuple[int, int, int]:
    """Recompute ``(byte_length, prime_count, last_prime)`` directly from ``w30_path``."""
    size = w30_path.stat().st_size
    if size == 0:
        raise ValueError(f"Wheel-30 file '{w30_path}' is empty.")

    with open(w30_path, "rb") as fh:
        b0 = fh.read(1)[0]
        if b0 != WHEEL30_BYTE0:
            raise ValueError(
                f"Invalid header byte 0x{b0:02X} in '{w30_path}' (expected 0x{WHEEL30_BYTE0:02X})."
            )
        fh.seek(0)
        set_bits = 0
        while True:
            chunk = fh.read(IO_CHUNK_BYTES)
            if not chunk:
                break
            set_bits += int.from_bytes(chunk, "little").bit_count()

    prime_count = 3 + set_bits
    last_list = tail_primes_from_w30(w30_path, 1)
    last_prime = last_list[-1] if last_list else 5
    write_w30_metadata(w30_path, size, prime_count, last_prime)
    return size, prime_count, last_prime


def open_or_recover_w30(w30_path: pathlib.Path) -> Tuple[int, int, int]:
    """Validate/recover ``w30_path`` and return ``(byte_length, prime_count, last_prime)``."""
    actual_size = w30_path.stat().st_size
    if actual_size == 0:
        raise ValueError(f"Wheel-30 file '{w30_path}' is empty.")

    with open(w30_path, "rb") as fh:
        b0 = fh.read(1)[0]
        if b0 != WHEEL30_BYTE0:
            raise ValueError(
                f"Invalid Wheel-30 byte 0 (0x{b0:02X}) in '{w30_path}'; expected 0x{WHEEL30_BYTE0:02X}."
            )

    mpath = meta_path_for(w30_path)
    if mpath.is_file():
        try:
            meta = json.loads(mpath.read_text(encoding="utf-8"))
            meta_len = int(meta["byte_length"])
            meta_cnt = int(meta["prime_count"])
            meta_last = int(meta["last_prime"])
            if 0 < meta_len <= actual_size and check_if_prime(meta_last):
                if actual_size > meta_len:
                    with open(w30_path, "r+b") as fh:
                        fh.truncate(meta_len)
                return meta_len, meta_cnt, meta_last
        except (OSError, KeyError, ValueError, TypeError):
            pass

    return rebuild_w30_metadata(w30_path)


class Wheel30Appender:
    """Crash-safe background appender for ``primes.w30`` + ``primes.w30.json``."""

    def __init__(
        self,
        w30_path: pathlib.Path,
        initial_bytes: int = 0,
        initial_prime_count: int = 0,
        initial_last_prime: int = 0,
        truncate_new: bool = False,
    ) -> None:
        self.w30_path = w30_path
        self.w30_path.parent.mkdir(parents=True, exist_ok=True)
        if truncate_new:
            with open(self.w30_path, "wb") as fh:
                fh.truncate(0)
            mpath = meta_path_for(self.w30_path)
            if mpath.exists():
                mpath.unlink()

        self._committed_bytes = initial_bytes
        self._committed_primes = initial_prime_count
        self._committed_last_prime = initial_last_prime

        self._queued_chunks: List[bytes] = []
        self._queued_bytes = 0
        self._queued_primes = 0
        self._queued_last_prime = initial_last_prime

        self._lock = threading.Lock()
        self._thread: Optional[threading.Thread] = None
        self.last_error: Optional[BaseException] = None
        self.last_completed_time = time.monotonic()

    def is_busy(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def wait(self) -> None:
        if self._thread is not None:
            self._thread.join()

    def has_pending(self) -> bool:
        with self._lock:
            return len(self._queued_chunks) > 0

    def queue_block(self, w30_bytes: bytes, prime_delta: int, last_prime: int) -> None:
        if not w30_bytes:
            return
        with self._lock:
            self._queued_chunks.append(w30_bytes)
            self._queued_bytes += len(w30_bytes)
            self._queued_primes += prime_delta
            if last_prime > self._queued_last_prime:
                self._queued_last_prime = last_prime

    def should_flush_now(self, interval: float) -> bool:
        if self.is_busy():
            return False
        with self._lock:
            queued_b = self._queued_bytes
        if queued_b >= FLUSH_HIGH_WATER_BYTES:
            return True
        return (time.monotonic() - self.last_completed_time) >= interval

    def flush_async(self) -> bool:
        if self.is_busy():
            return False
        with self._lock:
            if not self._queued_chunks:
                return False
            chunks = self._queued_chunks
            delta_bytes = self._queued_bytes
            delta_primes = self._queued_primes
            target_last_prime = max(self._committed_last_prime, self._queued_last_prime)
            base_bytes = self._committed_bytes
            base_primes = self._committed_primes

            self._queued_chunks = []
            self._queued_bytes = 0
            self._queued_primes = 0

        self._thread = threading.Thread(
            target=self._append_worker,
            args=(chunks, base_bytes, delta_bytes, base_primes, delta_primes, target_last_prime),
            daemon=False,
        )
        self._thread.start()
        return True

    def flush_sync(self) -> pathlib.Path:
        self.wait()
        if self.has_pending():
            self.flush_async()
            self.wait()
        return self.w30_path

    def _append_worker(
        self,
        chunks: List[bytes],
        base_bytes: int,
        delta_bytes: int,
        base_primes: int,
        delta_primes: int,
        target_last_prime: int,
    ) -> None:
        try:
            mode = "r+b" if self.w30_path.exists() else "wb"
            with open(self.w30_path, mode, buffering=16 * 1024 * 1024) as fh:
                fh.seek(base_bytes)
                for ch in chunks:
                    fh.write(ch)
                fh.flush()
                os.fdatasync(fh.fileno())

            new_bytes = base_bytes + delta_bytes
            new_primes = base_primes + delta_primes
            write_w30_metadata(self.w30_path, new_bytes, new_primes, target_last_prime)
            with self._lock:
                self._committed_bytes = new_bytes
                self._committed_primes = new_primes
                self._committed_last_prime = target_last_prime
            self.last_completed_time = time.monotonic()
        except BaseException as exc:
            self.last_error = exc
            with self._lock:
                self._queued_chunks = chunks + self._queued_chunks
                self._queued_bytes += delta_bytes
                self._queued_primes += delta_primes


# -------------
# CLI & Runner
# -------------

def resolve_w30_path(
    snapshot_arg: Optional[str], primes_dir: pathlib.Path
) -> pathlib.Path:
    if snapshot_arg is None:
        return primes_dir / DEFAULT_W30_FILENAME
    direct = pathlib.Path(snapshot_arg)
    if direct.is_file():
        return direct.resolve()
    in_primes = primes_dir / snapshot_arg
    if in_primes.is_file():
        return in_primes.resolve()
    return direct.resolve()


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    default_workers = max(1, min(os.cpu_count() or 4, 14))
    parser = argparse.ArgumentParser(
        description="Multi-process Wheel-30 bit-packed segmented prime sieve & query tool."
    )
    parser.add_argument(
        "snapshot",
        nargs="?",
        default=None,
        help=(
            f"Optional path to a .w30 file (default: primes/{DEFAULT_W30_FILENAME}), "
            "or 'start' to begin fresh from 0."
        ),
    )
    parser.add_argument(
        "--start",
        "--clean",
        action="store_true",
        dest="clean_start",
        help="Start fresh from 0 (overwriting primes.w30) instead of auto-resuming.",
    )
    parser.add_argument(
        "--pure-python",
        action="store_true",
        help="Force the pure-Python Wheel-30 engine instead of the auto-compiled C/ctypes kernel.",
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
        default=None,
        help=(
            f"Number range per segment, rounded to a multiple of 30 "
            f"(default: {NATIVE_DEFAULT_SIEVE_SIZE:,} native / {PURE_PY_DEFAULT_SIEVE_SIZE:,} pure-Python)."
        ),
    )
    parser.add_argument(
        "--save-interval",
        type=float,
        default=DEFAULT_SAVE_INTERVAL,
        help=f"Seconds between incremental disk flushes (default: {DEFAULT_SAVE_INTERVAL}).",
    )
    parser.add_argument(
        "--no-save",
        action="store_true",
        help="Disable writing to primes.w30.",
    )
    parser.add_argument(
        "--max-blocks",
        type=int,
        default=None,
        help="Optional number of sieve segments to run before exiting.",
    )
    parser.add_argument(
        "--until",
        type=int,
        default=None,
        help="Optional target upper integer bound (stops once covered_until >= N).",
    )
    parser.add_argument(
        "--primes-dir",
        type=pathlib.Path,
        default=DEFAULT_PRIMES_DIR,
        help=f"Directory for primes.w30 storage (default: {DEFAULT_PRIMES_DIR}).",
    )

    query = parser.add_argument_group("query / inspect primes.w30")
    query.add_argument(
        "--info",
        action="store_true",
        help="Print summary metadata for primes.w30 and exit.",
    )
    query.add_argument(
        "--check",
        type=int,
        default=None,
        metavar="N",
        help="O(1) primality lookup for integer N in primes.w30 and exit.",
    )
    query.add_argument(
        "--tail",
        type=int,
        default=None,
        metavar="K",
        help="Print the last K primes stored in primes.w30 and exit.",
    )
    query.add_argument(
        "--range",
        type=int,
        nargs=2,
        default=None,
        metavar=("START", "END"),
        help="Print all primes in [START, END] from primes.w30 and exit.",
    )
    return parser.parse_args(argv)


def handle_query_commands(args: argparse.Namespace) -> bool:
    if not (args.info or args.check is not None or args.tail is not None or args.range is not None):
        return False

    w30_path = resolve_w30_path(args.snapshot, args.primes_dir)
    if not w30_path.is_file():
        raise FileNotFoundError(f"Wheel-30 dataset not found at '{w30_path}'.")

    if args.info:
        byte_len, prime_cnt, last_p = open_or_recover_w30(w30_path)
        covered = 30 * byte_len
        mb = byte_len / (1024 * 1024)
        bpp = byte_len / prime_cnt if prime_cnt else 0.0
        print(f"File          : {w30_path}")
        print(f"Size          : {byte_len:,} bytes ({mb:,.2f} MiB, {bpp:.3f} bytes/prime)")
        print(f"Covered range : [0, {covered:,})")
        print(f"Total primes  : {prime_cnt:,} (density={prime_cnt / covered:.6f})")
        print(f"Last prime    : {last_p:,}")

    if args.check is not None:
        is_p = lookup_prime_in_w30(w30_path, args.check)
        print(f"{args.check:,} is {'PRIME' if is_p else 'NOT prime'}")

    if args.tail is not None:
        primes = tail_primes_from_w30(w30_path, args.tail)
        print(json.dumps(primes))

    if args.range is not None:
        lo, hi = args.range
        primes = list(iter_primes_in_range(w30_path, lo, hi))
        print(json.dumps(primes))

    return True


def run_sieve(args: argparse.Namespace, collect_primes: bool = False) -> array.array:
    """Run the Wheel-30 segmented prime sieve."""
    if args.workers < 1:
        raise ValueError("--workers must be >= 1")

    so_path: Optional[pathlib.Path] = None
    if not getattr(args, "pure_python", False):
        so_path = get_or_compile_native_kernel()
    use_native = so_path is not None
    engine_label = "native-c-l1d" if use_native else "pure-python"

    raw_sieve_size = (
        args.sieve_size
        if args.sieve_size is not None
        else (NATIVE_DEFAULT_SIEVE_SIZE if use_native else PURE_PY_DEFAULT_SIEVE_SIZE)
    )
    if raw_sieve_size < 30:
        raise ValueError("--sieve-size must be >= 30")

    rem30 = raw_sieve_size % 30
    sieve_size = raw_sieve_size if rem30 == 0 else raw_sieve_size + (30 - rem30)
    n_bytes_per_seg = sieve_size // 30
    half_size = 15 * n_bytes_per_seg
    workers = args.workers

    is_clean_start = args.clean_start or (
        args.snapshot is not None and args.snapshot.lower() in ("start", "clean")
    )
    snap_arg = None if is_clean_start else args.snapshot
    w30_path = resolve_w30_path(snap_arg, args.primes_dir)

    if not is_clean_start and w30_path.is_file():
        t0 = time.perf_counter()
        k_current, total_primes, last_prime = open_or_recover_w30(w30_path)
        dt = time.perf_counter() - t0
        print(
            f"Loaded Wheel-30 index [{engine_label}]: {w30_path} ({k_current / (1024 * 1024):,.2f} MiB) "
            f"in {dt * 1000:.1f} ms — {total_primes:,} primes, last = {last_prime:,}, resuming at {30 * k_current:,}"
        )
        truncate_new = False
    else:
        k_current = 0
        total_primes = 3
        last_prime = 5
        truncate_new = True
        print(
            f"{datetime.datetime.now():%Y-%m-%d %H:%M:%S} [start:{engine_label}] "
            f"Starting clean Wheel-30 sieve -> {w30_path}"
        )

    collected = array.array("Q")
    if collect_primes and k_current > 0 and w30_path.is_file():
        collected.extend(iter_primes_in_range(w30_path, 0, 30 * k_current - 1))

    appender: Optional[Wheel30Appender] = None
    if not args.no_save:
        appender = Wheel30Appender(
            w30_path=w30_path,
            initial_bytes=k_current,
            initial_prime_count=0 if k_current == 0 else total_primes,
            initial_last_prime=last_prime,
            truncate_new=truncate_new,
        )

    init_factor_limit = max(
        WORKER_INITIAL_FACTOR_LIMIT,
        math.isqrt(30 * (k_current + n_bytes_per_seg * 256)) * 2,
    )

    local_factors_arr = array.array("Q")
    local_factors_list: List[int] = []
    local_factors_ctypes: Optional[ctypes.Array] = None
    local_native_lib: Optional[ctypes.CDLL] = None
    local_native_outbuf: Optional[ctypes.Array] = None
    local_mv_tpl: Optional[memoryview] = None
    local_mv_zeros: Optional[memoryview] = None
    local_sieve_buf = bytearray()
    pool: Optional[mp.pool.Pool] = None

    so_arg = str(so_path) if so_path is not None else None
    if workers == 1:
        local_factors_arr = bootstrap_primes(init_factor_limit)
        local_factors_list = list(local_factors_arr)
        if use_native and so_path is not None:
            local_native_lib = load_native_cdll(so_path)
            local_factors_ctypes = (ctypes.c_uint64 * len(local_factors_arr)).from_buffer(
                local_factors_arr
            )
            local_native_outbuf = (ctypes.c_uint8 * n_bytes_per_seg)()
        else:
            mega_b, zeros_b = build_weighted_wheel_buffers(half_size)
            local_mv_tpl = memoryview(mega_b)
            local_mv_zeros = memoryview(zeros_b)
            local_sieve_buf = bytearray(half_size)
    else:
        pool = mp.Pool(
            processes=workers,
            initializer=_init_worker,
            initargs=(n_bytes_per_seg, init_factor_limit, so_arg, True),
        )

    # Deeper batch queue (20x workers) minimizes end-of-batch worker drain idle time.
    target_segments_per_batch = 1 if workers == 1 else workers * (24 if use_native else 16)
    imap_chunksize = 2 if (use_native and workers > 1) else 1
    blocks_done = 0

    try:
        while True:
            if args.max_blocks is not None and blocks_done >= args.max_blocks:
                break
            if args.until is not None and 30 * k_current >= args.until:
                break

            t_loop = time.perf_counter()
            batch_blocks = target_segments_per_batch
            if args.max_blocks is not None:
                batch_blocks = min(batch_blocks, args.max_blocks - blocks_done)
            if args.until is not None:
                needed_bytes = max(1, (args.until - 30 * k_current + 29) // 30)
                needed_blocks = max(1, (needed_bytes + n_bytes_per_seg - 1) // n_bytes_per_seg)
                batch_blocks = min(batch_blocks, needed_blocks)

            k_end = k_current + batch_blocks * n_bytes_per_seg
            end_number = 30 * k_end
            max_pf = math.isqrt(end_number)

            starting_from_zero = k_current == 0
            new_primes = 3 if starting_from_zero else 0

            t_sieve_start = time.perf_counter()
            if workers == 1:
                if max_pf > local_factors_list[-1]:
                    local_factors_arr = bootstrap_primes(max_pf * 2)
                    local_factors_list = list(local_factors_arr)
                    if local_native_lib is not None:
                        local_factors_ctypes = (
                            ctypes.c_uint64 * len(local_factors_arr)
                        ).from_buffer(local_factors_arr)
                num_pf = bisect.bisect_right(local_factors_list, max_pf)
                if local_native_lib is not None and local_factors_ctypes is not None:
                    seg_cnt, seg_last, seg_w30 = sieve_wheel30_blocks_native(
                        local_native_lib,
                        k_current,
                        n_bytes_per_seg,
                        local_factors_ctypes,
                        num_pf,
                        local_native_outbuf,
                    )
                else:
                    assert local_mv_tpl is not None and local_mv_zeros is not None
                    seg_cnt, seg_last, seg_w30 = sieve_wheel30_blocks_python(
                        k_current,
                        n_bytes_per_seg,
                        local_factors_list,
                        FIRST_NON_WHEEL_PRIME_INDEX,
                        num_pf,
                        local_mv_tpl,
                        local_mv_zeros,
                        local_sieve_buf,
                    )
                results = [(seg_cnt, seg_last, seg_w30)]
            else:
                assert pool is not None
                tasks = [
                    (k_current + i * n_bytes_per_seg, n_bytes_per_seg, max_pf)
                    for i in range(batch_blocks)
                ]
                eff_chunk = min(imap_chunksize, max(1, batch_blocks // workers))
                results = list(pool.imap(_sieve_worker_w30, tasks, chunksize=eff_chunk))
            t_sieve = time.perf_counter() - t_sieve_start

            t_merge_start = time.perf_counter()
            for i, (seg_cnt, seg_last, seg_w30) in enumerate(results):
                new_primes += seg_cnt
                if seg_last > last_prime:
                    last_prime = seg_last
                if appender is not None:
                    seg_delta = (seg_cnt + 3) if (starting_from_zero and i == 0) else seg_cnt
                    appender.queue_block(seg_w30, seg_delta, last_prime)
                if collect_primes:
                    collected.extend(
                        unpack_wheel30_bytes(seg_w30, k_start=k_current + i * n_bytes_per_seg)
                    )

            if starting_from_zero:
                total_primes = new_primes
            else:
                total_primes += new_primes

            if appender is not None:
                if appender.should_flush_now(args.save_interval):
                    appender.flush_async()
                if appender.last_error is not None:
                    print(f"Warning: disk flush error: {appender.last_error}", file=sys.stderr)
                    appender.last_error = None
            t_merge = time.perf_counter() - t_merge_start

            k_current = k_end
            blocks_done += batch_blocks

            dt_total = time.perf_counter() - t_loop
            batch_span = batch_blocks * sieve_size
            rate_m = (batch_span / dt_total) / 1_000_000 if dt_total > 0 else 0.0
            density = total_primes / end_number
            size_mib = k_current / (1024 * 1024)
            save_tag = " [flushing]" if (appender is not None and appender.is_busy()) else ""
            print(
                f"{datetime.datetime.now():%Y-%m-%d %H:%M:%S} "
                f"segs={batch_blocks} workers={workers} "
                f"total={dt_total:.3f}s (sieve={t_sieve:.3f}s io={t_merge:.3f}s, {rate_m:,.0f}M/s) "
                f"@ {end_number:,} found: {total_primes:,} new: {new_primes:,} "
                f"density={density:.6f} w30={size_mib:,.1f}MiB last: {last_prime:,}{save_tag}"
            )

    except KeyboardInterrupt:
        print("\nInterrupted by user — flushing final Wheel-30 blocks...")
    finally:
        if pool is not None:
            pool.terminate()
            pool.join()
        if appender is not None:
            had_pending = appender.is_busy() or appender.has_pending()
            saved_path = appender.flush_sync()
            if had_pending:
                print(
                    f"Flushed {total_primes:,} primes ({k_current / (1024 * 1024):,.2f} MiB) to {saved_path}"
                )

    return collected


def main(argv: Optional[Sequence[str]] = None) -> None:
    args = parse_args(argv)
    try:
        if handle_query_commands(args):
            return
        run_sieve(args, collect_primes=False)
    except (FileNotFoundError, ValueError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
