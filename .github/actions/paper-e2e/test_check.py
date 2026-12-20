import tempfile
import unittest
from pathlib import Path

from check import check


PAPER = """[Server thread/INFO]: Starting minecraft server version 26.3
[Server thread/INFO]: This server is running Paper version 26.3-277 (Implementing API version 26.3.build.277-stable)"""
SUMMARY = "  Total: 2\n  Passed: \x1b[32m2\x1b[39m\n  Failed: 0\n  Duration: 1.0s"


class PaperRunTest(unittest.TestCase):
    def test_accepts_colour_output_and_ignores_chat(self):
        check(PAPER, "[MC] Total: 0\n" + SUMMARY)

    def test_unrelated_server_and_missing_runtime_method_fail_even_with_passing_bots(self):
        for log in (PAPER.replace("26.3", "26.1.2"), PAPER.replace("277", "278"),
                    PAPER + "\nCaused by: java.lang.NoSuchMethodError: missing",
                    PAPER + "\n[ViaVersion] Enabling ViaVersion v5.13.2",
                    PAPER + "\nFailed to register events for Example"):
            with self.subTest(log=log), self.assertRaises(ValueError):
                check(log, SUMMARY)

    def test_a_healthy_final_boot_does_not_hide_broken_linkage_on_an_earlier_restart(self):
        with tempfile.TemporaryDirectory() as root:
            first, final = (Path(root) / f"generation-{n}.log" for n in (1, 2))
            first.write_text(PAPER + "\njava.lang.NoSuchFieldError: SWING_ANIMATION")
            final.write_text(PAPER)
            with self.assertRaisesRegex(ValueError, "generation-1.log: .*NoSuchFieldError"):
                check(PAPER, SUMMARY, crash=True, restarts=[first, final])

    def test_no_match_and_partial_runs_are_not_a_pass(self):
        for output in ("", "Total: 0\nPassed: 0\nFailed: 0\nAll tests passed!",
                       "Total: 2\nPassed: 1\nFailed: 1", SUMMARY + "\n" + SUMMARY):
            with self.subTest(output=output), self.assertRaises(ValueError):
                check(PAPER, output)

    def test_every_requested_spec_must_actually_run(self):
        gallery = ('Filtering test files with patterns: ["gallery","drawers"]\n'
                   'Running tests from: /test/gallery.spec.js\n  Test: open gallery\n')
        drawers = 'Running tests from: /test/drawers.spec.js\n'
        for partial in (gallery, gallery + drawers, ''):
            with self.assertRaises(ValueError):
                check(PAPER, partial + SUMMARY, profile=True)
        check(PAPER, gallery + drawers + '  Test: collect a drawer\n' + SUMMARY, profile=True)

    def test_paper_console_prompt_can_share_a_line_with_runner_output(self):
        profile = ('Filtering test files with patterns: ["market","measurement-period"]\n'
                   'Running tests from: market.spec.js\n  Test: market closed\n'
                   'Running tests from: measurement-period.spec.js\n')
        check(PAPER, profile + "[MC] >   Test: measurement rollover\n" + SUMMARY, profile=True)
        for text in ("[MC] [Server thread/INFO]:   Test: measurement rollover",
                     "[MC] >   Test: skipped - SKIPPED (filter: other)\n  Test: measurement rollover",
                     "  Test: measurement rollover\n[MC] > [WARNING] Server exited with code: 1"):
            with self.subTest(text=text), self.assertRaises(ValueError):
                check(PAPER, profile + text + "\n" + SUMMARY, profile=True)

    def test_only_explicit_profiles_allow_file_selection_and_crash_shutdown(self):
        filtered = ('Filtering test files with patterns: ["parkour"]\n'
                    'Running tests from: /src/test/e2e/parkour.spec.js\n  Test: first\n  Test: second\n' + SUMMARY)
        check(PAPER, filtered, profile=True)
        forced = "[WARNING] Server did not stop gracefully, forcing shutdown...\n" + SUMMARY
        check(PAPER, forced.replace(SUMMARY, filtered), profile=True, crash=True)
        for log in (filtered, "Test: player - SKIPPED (filter: a)\n" + SUMMARY,
                    forced, "[WARNING] Server exited with code: 1\n" + SUMMARY):
            with self.subTest(log=log), self.assertRaises(ValueError):
                check(PAPER, log)
        with self.assertRaises(ValueError):
            check(PAPER, "[WARNING] Server exited with code: 1\n" + filtered, profile=True, crash=True)


class PaperProbeTest(unittest.TestCase):
    def test_requires_a_single_completed_run_and_clean_shutdown(self):
        from probe import verify
        marker = "[ArcTest] PROBE_OK"
        success = f"\n[12:22:13] [Server thread/INFO]: {marker}"
        verify(PAPER + success, marker)
        for log in (PAPER, PAPER + success * 2, PAPER + success + "\n[Server thread/ERROR]: disable failed",
                    PAPER + f"\n[Server thread/WARN]: Failed before reporting {marker}",
                    PAPER + success + " not reached"):
            with self.subTest(log=log), self.assertRaises(ValueError):
                verify(log, marker)
        with self.assertRaisesRegex(ValueError, "NoClassDefFoundError"):
            verify(PAPER + success, marker, "java.lang.NoClassDefFoundError: example/Plugin")
