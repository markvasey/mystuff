#!/usr/bin/env python3
"""Unit and integration tests for FindPrimes/findPrimes6.py."""

import array
import json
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


class FindPrimes6Tests(unittest.TestCase):
    def test_check_if_prime_excludes_1_and_9_and_includes_2_and_5(self) -> None:
        for composite in (0, 1, 4, 6, 8, 9, 15, 21, 25, 49, 121, 1_330_022, 72_629_945):
            self.assertFalse(fp6.check_if_prime(composite), f"{composite} should not be prime")
        for prime in (2, 3, 5, 7, 11, 13, 17, 19, 99_991, 400_772_819):
            self.assertTrue(fp6.check_if_prime(prime), f"{prime} should be prime")

    def test_bootstrap_primes_exact(self) -> None:
        expected = reference_primes(100_000)
        actual = list(fp6.bootstrap_primes(100_000))
        self.assertEqual(actual, expected)
        self.assertNotIn(1, actual)
        self.assertNotIn(9, actual)
        self.assertIn(2, actual)
        self.assertIn(5, actual)

    def test_wheel_segmented_sieve_arbitrary_odd_starts(self) -> None:
        truth = reference_primes(1_500_000)
        base = fp6.bootstrap_primes(2_000)
        mega_tpl, zeros = fp6.build_wheel_buffers(300_000)
        factors = base[fp6.FIRST_NON_WHEEL_PRIME_INDEX :]

        # Test every odd last-digit residue (1, 3, 5, 7, 9) and non-multiple-of-10 sizes.
        for start_n in (19, 21, 23, 25, 27, 29, 100_001, 100_003, 100_005, 100_007, 100_009, 610_513):
            for seg_size in (1_000, 510_510, 555_556):
                end_n = start_n + seg_size
                expected = [p for p in truth if start_n <= p < end_n]
                actual = list(
                    fp6._sieve_segment_local(start_n, seg_size, factors, mega_tpl, zeros)
                )
                self.assertEqual(
                    actual,
                    expected,
                    f"Mismatch for segment [{start_n}, {end_n})",
                )

    def test_load_repairs_legacy_9_and_truncated_json(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            tmp = pathlib.Path(tmpdir)

            # Case 1: Legacy format [3, 7, 9, 11, ...] missing closing ']' and cut off mid-token '2'
            truncated_legacy = tmp / "primes-20250130_000001.txt"
            truncated_legacy.write_bytes(b"[3, 7, 9, 11, 13, 17, 19, 23, 2")
            loaded, is_clean = fp6.load_primes_snapshot(truncated_legacy)
            self.assertFalse(is_clean)
            self.assertEqual(list(loaded), [2, 3, 5, 7, 11, 13, 17, 19, 23])

            # Case 2: Truncated right after a valid complete prime (like Jan 30 files)
            truncated_complete_tok = tmp / "primes-20250130_000002.txt"
            truncated_complete_tok.write_bytes(b"[3, 7, 9, 11, 13, 17, 19, 23, 29")
            loaded2, is_clean2 = fp6.load_primes_snapshot(truncated_complete_tok)
            self.assertFalse(is_clean2)
            self.assertEqual(list(loaded2), [2, 3, 5, 7, 11, 13, 17, 19, 23, 29])

            # Case 3: Corrupt mid-stream composites (like old data/primes.txt) are rejected
            corrupt = tmp / "corrupt.txt"
            corrupt.write_text(json.dumps([2, 3, 5, 7, 11, 13, 17, 19, 22, 24, 25]))
            with self.assertRaises(ValueError):
                fp6.load_primes_snapshot(corrupt)

    def test_clean_start_and_resume_across_all_prime_endings(self) -> None:
        expected_2m = reference_primes(2_000_000)
        with tempfile.TemporaryDirectory() as tmpdir:
            pdir = pathlib.Path(tmpdir) / "primes"
            pdir.mkdir()

            # Test resuming from snapshots whose last prime ends in 1, 3, 7, and 9.
            for cutoff in (150_001, 150_053, 150_007, 150_019):
                seed = [p for p in expected_2m if p <= cutoff]
                snap = pdir / "primes-20260101_000000.txt"
                snap.write_text(json.dumps(seed))

                args = fp6.parse_args(
                    [
                        str(snap),
                        "--primes-dir",
                        str(pdir),
                        "--workers",
                        "2",
                        "--sieve-size",
                        "200000",
                        "--max-blocks",
                        "4",
                        "--no-save",
                    ]
                )
                result = fp6.run_sieve(args)
                max_val = result[-1]
                expected_slice = [p for p in expected_2m if p <= max_val]
                self.assertEqual(list(result), expected_slice)

    def test_incremental_sendfile_saver_and_safe_pruning(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            pdir = pathlib.Path(tmpdir) / "primes"
            pdir.mkdir()
            # Subdirectory like primes/old must never cause an error or get deleted.
            old_subdir = pdir / "old"
            old_subdir.mkdir()

            saver = fp6.SnapshotSaver(folder=pdir, keep_files=3)
            data = array.array("Q", reference_primes(5_000))

            first_path = saver.save_sync(data[:200])
            self.assertIsNotNone(first_path)
            self.assertEqual(json.loads(first_path.read_text()), list(data[:200]))

            # Subsequent saves use os.sendfile incremental append + atomic os.replace
            for end_idx in (350, 500, 600, len(data)):
                saved_path = saver.save_sync(data[:end_idx])
                self.assertIsNotNone(saved_path)
                self.assertEqual(json.loads(saved_path.read_text()), list(data[:end_idx]))

            kept_files = sorted(
                p for p in pdir.iterdir() if p.is_file() and p.name.startswith("primes-")
            )
            self.assertEqual(len(kept_files), 3)
            self.assertTrue(old_subdir.is_dir())
            # Largest/latest snapshot must contain the full dataset
            latest = fp6.find_latest_snapshot(pdir)
            self.assertIsNotNone(latest)
            loaded, is_clean = fp6.load_primes_snapshot(latest)
            self.assertTrue(is_clean)
            self.assertEqual(list(loaded), list(data))


if __name__ == "__main__":
    unittest.main()
