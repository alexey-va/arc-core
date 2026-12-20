import tempfile
import unittest
from pathlib import Path

from check import check


PAPER = """[Server thread/INFO]: Starting minecraft server version 26.3
[Server thread/INFO]: This server is running Paper version 26.3-277 (Implementing API version 26.3.build.277-stable)"""
SUMMARY = "  Total: 2\n  Passed: \x1b[32m2\x1b[39m\n  Failed: 0\n  Duration: 1.0s"
TWO_TESTS = ("Found 1 test file(s)\nRunning tests from: /test/market.spec.js\n"
             "  Test: place order\n  Test: collect order\n")
RUN = TWO_TESTS + SUMMARY


class PaperRunTest(unittest.TestCase):
    def test_accepts_colour_output_and_ignores_chat(self):
        check(PAPER, "[MC] Total: 0\n" + RUN)

    def test_unrelated_server_and_missing_runtime_method_fail_even_with_passing_bots(self):
        for log in (PAPER.replace("26.3", "26.1.2"), PAPER.replace("277", "278"),
                    PAPER + "\nCaused by: java.lang.NoSuchMethodError: missing",
                    PAPER + "\n[ViaVersion] Enabling ViaVersion v5.13.2",
                    PAPER + "\nFailed to register events for Example"):
            with self.subTest(log=log), self.assertRaises(ValueError):
                check(log, RUN)

    def test_a_healthy_final_boot_does_not_hide_broken_linkage_on_an_earlier_restart(self):
        with tempfile.TemporaryDirectory() as root:
            first, final = (Path(root) / f"generation-{n}.log" for n in (1, 2))
            first.write_text(PAPER + "\njava.lang.NoSuchFieldError: SWING_ANIMATION")
            final.write_text(PAPER)
            with self.assertRaisesRegex(ValueError, "generation-1.log: .*NoSuchFieldError"):
                check(PAPER, RUN, crash=True, restarts=[first, final])

    def test_no_match_and_partial_runs_are_not_a_pass(self):
        for output in ("", "Total: 0\nPassed: 0\nFailed: 0\nAll tests passed!",
                       TWO_TESTS + "Total: 2\nPassed: 1\nFailed: 1", RUN + "\n" + SUMMARY,
                       RUN.replace("Found 1", "Found 2"), RUN.replace("  Test: collect order", "")):
            with self.subTest(output=output), self.assertRaises(ValueError):
                check(PAPER, output)

    def test_an_empty_unfiltered_spec_cannot_hide_behind_another_passing_file(self):
        maps = "Running tests from: /test/authored-maps.spec.js\n"
        run = TWO_TESTS.replace("Found 1", "Found 2") + maps + "[MC]   Test: chat message\n"
        with self.assertRaisesRegex(ValueError, "authored-maps"):
            check(PAPER, run + SUMMARY)
        check(PAPER, run.replace("  Test: collect order\n", "") + "  Test: queue on Deadwood\n" + SUMMARY)

    def test_every_requested_spec_must_actually_run(self):
        gallery = ('Filtering test files with patterns: ["gallery","drawers"]\n'
                   'Found 2 test file(s) matching filter: gallery,drawers\n'
                   'Running tests from: /test/gallery.spec.js\n  Test: open gallery\n')
        drawers = 'Running tests from: /test/drawers.spec.js\n'
        missing = gallery.replace('Found 2', 'Found 1') + '  Test: close gallery\n'
        for partial in (missing, gallery + drawers, ''):
            with self.assertRaises(ValueError):
                check(PAPER, partial + SUMMARY, profile=True)
        check(PAPER, gallery + drawers + '  Test: collect a drawer\n' + SUMMARY, profile=True)

    def test_paper_console_prompt_can_share_a_line_with_runner_output(self):
        profile = ('Filtering test files with patterns: ["market","measurement-period"]\n'
                   'Found 2 test file(s) matching filter: market,measurement-period\n'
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
                    'Found 1 test file(s) matching filter: parkour\n'
                    'Running tests from: /src/test/e2e/parkour.spec.js\n  Test: first\n  Test: second\n' + SUMMARY)
        check(PAPER, filtered, profile=True)
        forced = "[WARNING] Server did not stop gracefully, forcing shutdown...\n" + RUN
        check(PAPER, forced.replace(RUN, filtered), profile=True, crash=True)
        for log in (filtered, "Test: player - SKIPPED (filter: a)\n" + RUN,
                    forced, "[WARNING] Server exited with code: 1\n" + RUN):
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

    def test_only_the_packetevents_release_lookup_403_is_a_warning(self):
        from probe import verify
        marker = "[ArcTest] PROBE_OK"
        healthy = PAPER + f"\n[Server thread/INFO]: {marker}\n"
        warning = """[packetevents-update-check-thread/WARN]:
java.lang.IllegalStateException: Failed to parse packetevents version!
    at PacketEvents.jar//com.github.retrooper.packetevents.util.updatechecker.UpdateChecker.checkLatestReleasedVersion(UpdateChecker.java:59) ~[?:?]
    at java.base/java.lang.Thread.run(Thread.java:1474) ~[?:?]
Caused by: java.io.IOException: Server returned HTTP response code: 403 for URL: https://api.github.com/repos/retrooper/packetevents/releases/latest
"""
        verify(healthy + warning, marker, warning)
        for log in (warning.replace("403", "500"), warning.replace("releases/latest", "other"),
                    warning.replace("checkLatestReleasedVersion", "onEnable"),
                    warning.replace("Failed to parse packetevents version!", "Plugin failed"),
                    warning + "java.lang.IllegalStateException: cart failed",
                    warning + "java.lang.NullPointerException\n\tat test.Probe.stop(Probe.java:93)",
                    warning + "java.lang.AssertionError",
                    warning + "[Server thread/ERROR]: disable failed"):
            with self.subTest(log=log), self.assertRaises(ValueError):
                verify(healthy, marker, log)
        with self.assertRaisesRegex(ValueError, "successful probe marker"):
            verify(PAPER + "\n" + warning, marker)
