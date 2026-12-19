"""Reject the wrong server, broken plugin linkage or a green zero-test Plugwright run."""
import os
import re
import sys
from pathlib import Path


def check(paper, runner, *, profile=False, crash=False):
    versions = re.findall(r"Starting minecraft server version (\S+)", paper)
    if versions != ["26.3"] or "Implementing API version 26.3.build.277-stable" not in paper:
        raise ValueError(f"Expected Paper 26.3 build 277, observed {versions}")
    failure = re.search(
        r"(?:Linkage|NoClassDefFound|NoSuchMethod|NoSuchField|AbstractMethod|IncompatibleClassChange|"
        r"UnsupportedClassVersion|ExceptionInInitializer|Verify)Error\b|"
        r"Error occurred while enabling |Could not load plugin |Failed to register events for ",
        paper + "\n" + runner,
    )
    if failure:
        raise ValueError(f"Paper startup/linkage failure: {failure.group()}")
    # Plugwright 2.0.4 also prints 'All tests passed!' when a filter selects nothing.
    plain = re.sub(r"\x1b\[[0-9;]*m", "", runner)
    if re.search(r"(?m)^\s*Test: .* - SKIPPED \(filter:", plain) or (
        not profile and re.search(r"(?m)^Filtering test files with patterns:", plain)
    ):
        raise ValueError("Unexpected Plugwright filter")
    # ARC's crash profile deliberately halts the initial JVM. Plugwright 2.0.4
    # attaches its exit listener after that JVM died, so its stop timer expires.
    for warning in re.findall(r"(?m)^\[WARNING\] (Server exited with code: .*|Server did not stop gracefully.*)$", plain):
        if not (crash and (warning == "Server exited with code: 86" or warning.startswith("Server did not stop gracefully"))):
            raise ValueError(warning)
    counts = re.findall(r"(?m)^\s*Total:\s*(\d+)\s+Passed:\s*(\d+)\s+Failed:\s*(\d+)\s*$", plain)
    if len(counts) != 1:
        raise ValueError(f"Expected one Plugwright summary, got {len(counts)}")
    total, passed, failed = map(int, counts[0])
    if not total or passed != total or failed:
        raise ValueError(f"Plugwright total={total} passed={passed} failed={failed}")
    print(f"Paper 26.3 build 277: {passed} Plugwright tests passed")


if __name__ == "__main__":
    log = Path(sys.argv[1])
    run = log.parents[1]
    check(log.read_text(), run.with_name(run.name + "-e2e.log").read_text(),
          profile="--profile" in sys.argv, crash=os.getenv("ARC_CONTRACT_CRASH_FIXTURE") == "1")
