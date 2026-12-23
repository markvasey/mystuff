#!/usr/bin/env python3
"""Unit and integration tests for Wheel-30 bit-packed FindPrimes/findPrimes6.py."""

import bisect
import ctypes
import math
import pathlib
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import findPrimes6 as fp6


def reference_primes(limit: int) -> list[int]:
    """Simple textbook Sieve of Eratosthenes for ground-truth verification."""
    if limit < 2:
        return []
    is_p = bytearray(b"\x01") * (limit + 1)
    is_p[0] = is_p[1] = 0
    for n in range(2, int(limit**0.5) + 1):
        if is_p[n]:
            for mult in range(n * n, limit + 1, n):
                is_p[mult] = 0
    return [i for i, flag in enumerate(is_p) if flag]


class FindPrimes6Wheel30Tests(unittest.TestCase):
    def test_check_if_prime_excludes_1_and_9_and_includes_2_and_5(self) -> None:
        for composite in (0, 1, 4, 6, 8, 9, 15, 21, 25, 49, 121, 1_330_022, 72_629_945):
            self.assertFalse(fp6.check_if_prime(composite), f"{composite} should not be prime")
        for prime in (2, 3, 5, 7, 11, 13, 17, 19, 99_991, 400_772_819, 11_848_772_783):
            self.assertTrue(fp6.check_if_prime(prime), f"{prime} should be prime")

    def test_bootstrap_primes_exact(self) -> None:
        expected = reference_primes(100_000)
        actual = list(fp6.bootstrap_primes(100_000))
        self.assertEqual(actual, expected)

    def test_sieve_wheel30_python_and_native_parity_across_offsets(self) -> None:
        truth = reference_primes(2_400_000)
        factors_arr = fp6.bootstrap_primes(200_000)
        factors_list = list(factors_arr)
        mega_tpl, zeros = fp6.build_weighted_wheel_buffers(15 * 70_000)
        mv_tpl = memoryview(mega_tpl)
        mv_zeros = memoryview(zeros)

        so_path = fp6.get_or_compile_native_kernel()
        self.assertIsNotNone(so_path, "Native C++ kernel should compile with g++")
        lib = fp6.load_native_cdll(so_path)
        factors_ctypes = (ctypes.c_uint64 * len(factors_arr)).from_buffer(factors_arr)

        # Include multi-L1d-tile (70,000 > 2 * 32,768) and high 12B+ offsets!
        test_cases = (
            (0, 1, True),
            (0, 500, True),
            (1, 1_234, True),
            (10_000, 70_000, True),
            (400_080_000, 70_000, False),  # 12.0024B offset (> 32KiB L1d tile boundary)
        )
        for k_start, n_bytes, check_truth in test_cases:
            lo = 30 * k_start
            hi = 30 * (k_start + n_bytes)
            max_pf = math.isqrt(hi)
            num_pf = bisect.bisect_right(factors_list, max_pf)

            reuse_buf = bytearray(15 * n_bytes)
            py_cnt, py_last, py_raw = fp6.sieve_wheel30_blocks_python(
                k_start,
                n_bytes,
                factors_list,
                fp6.FIRST_NON_WHEEL_PRIME_INDEX,
                num_pf,
                mv_tpl,
                mv_zeros,
                reuse_buf,
            )
            c_cnt, c_last, c_raw = fp6.sieve_wheel30_blocks_native(
                lib, k_start, n_bytes, factors_ctypes, num_pf
            )
            self.assertEqual(c_raw, py_raw, f"Native vs Python byte mismatch at k_start={k_start}")
            self.assertEqual((c_cnt, c_last), (py_cnt, py_last))

            if check_truth:
                expected = [p for p in truth if lo <= p < hi]
                unpacked = fp6.unpack_wheel30_bytes(py_raw, k_start=k_start)
                self.assertEqual(unpacked, expected, f"Truth mismatch for [{lo}, {hi})")

    def test_cross_engine_start_and_resume_pure_python_and_native(self) -> None:
        expected = reference_primes(1_800_000)
        with tempfile.TemporaryDirectory() as tmpdir:
            pdir = pathlib.Path(tmpdir) / "primes"

            # Step 1: Clean start using --pure-python for [0, 900,000)
            args1 = fp6.parse_args(
                [
                    "--start",
                    "--pure-python",
                    "--primes-dir",
                    str(pdir),
                    "--workers",
                    "3",
                    "--sieve-size",
                    "300000",
                    "--max-blocks",
                    "3",
                ]
            )
            fp6.run_sieve(args1)
            w30 = pdir / "primes.w30"
            self.assertEqual(w30.stat().st_size, 900_000 // 30)

            # Step 2: Resume using native C/ctypes engine for [900,000, 1,800,000)
            args2 = fp6.parse_args(
                [
                    "--primes-dir",
                    str(pdir),
                    "--workers",
                    "3",
                    "--sieve-size",
                    "300000",
                    "--max-blocks",
                    "3",
                ]
            )
            collected = fp6.run_sieve(args2, collect_primes=True)
            self.assertEqual(w30.stat().st_size, 1_800_000 // 30)
            self.assertEqual(list(collected), [p for p in expected if p < 1_800_000])

            expected_set = set(expected)
            for test_n in (0, 1, 2, 3, 4, 5, 6, 7, 9, 11, 15, 25, 29, 30, 31, 999_983, 1_799_999):
                self.assertEqual(fp6.lookup_prime_in_w30(w30, test_n), test_n in expected_set)

            self.assertEqual(
                list(fp6.iter_primes_in_range(w30, 2, 200)),
                [p for p in expected if 2 <= p <= 200],
            )
            self.assertEqual(fp6.tail_primes_from_w30(w30, 25), expected[-25:])

    def test_crash_recovery_truncates_uncommitted_tail_and_rebuilds_missing_meta(self) -> None:
        expected = [p for p in reference_primes(300_000) if p < 300_000]
        with tempfile.TemporaryDirectory() as tmpdir:
            pdir = pathlib.Path(tmpdir) / "primes"
            args = fp6.parse_args(
                [
                    "--start",
                    "--primes-dir",
                    str(pdir),
                    "--workers",
                    "1",
                    "--sieve-size",
                    "300000",
                    "--max-blocks",
                    "1",
                ]
            )
            fp6.run_sieve(args)
            w30 = pdir / "primes.w30"
            mpath = fp6.meta_path_for(w30)
            committed_size = w30.stat().st_size

            with open(w30, "ab") as fh:
                fh.write(b"\xff" * 123)

            byte_len, cnt, last_p = fp6.open_or_recover_w30(w30)
            self.assertEqual((byte_len, w30.stat().st_size, cnt, last_p), (committed_size, committed_size, len(expected), expected[-1]))

            mpath.unlink()
            byte_len2, cnt2, last_p2 = fp6.open_or_recover_w30(w30)
            self.assertEqual((byte_len2, cnt2, last_p2), (committed_size, len(expected), expected[-1]))
            self.assertTrue(mpath.is_file())


if __name__ == "__main__":
    unittest.main()
