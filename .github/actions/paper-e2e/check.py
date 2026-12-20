"""Reject the wrong server, broken plugin linkage or a green zero-test Plugwright run."""
import json
import os
import re
import sys
from pathlib import Path


def check_server(paper, runner=""):
    versions = re.findall(r"Starting minecraft server version (\S+)", paper)
    if versions != ["26.3"] or "Implementing API version 26.3.build.277-stable" not in paper:
        raise ValueError(f"Expected Paper 26.3 build 277, observed {versions}")
    if re.search(r"\[(?:ViaVersion|ViaBackwards)\] (?:Loading|Enabling)", paper):
        raise ValueError("Expected a native 26.3 connection, found a protocol translator")
    failure = re.search(
        r"(?:Linkage|NoClassDefFound|NoSuchMethod|NoSuchField|AbstractMethod|IncompatibleClassChange|"
        r"UnsupportedClassVersion|ExceptionInInitializer|Verify)Error\b|"
        r"Error occurred while enabling |Could not load plugin |Failed to register events for ",
        paper + "\n" + runner,
    )
    if failure:
        raise ValueError(f"Paper startup/linkage failure: {failure.group()}")


def check(paper, runner, *, profile=False, crash=False, restarts=()):
    check_server(paper, runner)
    # A replacement process logs to its own file. Its errors disappear from
    # latest.log at the next boot and never reach Plugwright's initial console.
    for restart in restarts:
        try:
            check_server(restart.read_text())
        except ValueError as error:
            raise ValueError(f"{restart.name}: {error}") from error
    # Plugwright 2.0.4 also prints 'All tests passed!' when a filter selects nothing.
    plain = re.sub(r"\x1b\[[0-9;]*m", "", runner)
    # Paper's prompt has no newline and can precede a test, a skip or a warning.
    # Leave prefixed server and player messages intact.
    plain = re.sub(r"(?m)^(?:\[MC\] > )+", "", plain)
    if re.search(r"(?m)^\s*Test: .* - SKIPPED \(filter:", plain) or (
        not profile and re.search(r"(?m)^Filtering test files with patterns:", plain)
    ):
        raise ValueError("Unexpected Plugwright filter")
    # Plugwright reports success when an imported spec registers no tests.
    # An unrelated file can still make the overall total positive.
    sections = re.split(r"(?m)^Running tests from: (.+?[.]spec[.]js)$", plain)
    files = sections[1::2]
    found = re.findall(r"(?m)^Found (\d+) test file\(s\)", plain)
    if not files or found != [str(len(files))]:
        raise ValueError(f"Plugwright found {found} test files but reported {len(files)}")
    started = 0
    for file, output in zip(files, sections[2::2]):
        cases = re.findall(r"(?m)^  Test: .+", output)
        if not cases:
            raise ValueError(f"No Plugwright tests ran in {file}")
        started += len(cases)
    if profile:
        # Plugwright uses OR between patterns and succeeds even if one entire spec disappears.
        filters = re.findall(r"(?m)^Filtering test files with patterns: (.+)$", plain)
        if len(filters) != 1:
            raise ValueError(f"Expected one explicit Plugwright profile, got {len(filters)}")
        selected = set(json.loads(filters[0]))
        ran = {Path(file).name.removesuffix(".spec.js") for file in files}
        if not selected or selected != ran:
            raise ValueError(f"Plugwright selected {sorted(selected)}, executed {sorted(ran)}")
    # ARC's crash profile deliberately halts the initial JVM. Plugwright 2.0.4
    # attaches its exit listener after that JVM died, so its stop timer expires.
    for warning in re.findall(r"(?m)^\[WARNING\] (Server exited with code: .*|Server did not stop gracefully.*)$", plain):
        if not (crash and (warning == "Server exited with code: 86" or warning.startswith("Server did not stop gracefully"))):
            raise ValueError(warning)
    counts = re.findall(r"(?m)^\s*Total:\s*(\d+)\s+Passed:\s*(\d+)\s+Failed:\s*(\d+)\s*$", plain)
    if len(counts) != 1:
        raise ValueError(f"Expected one Plugwright summary, got {len(counts)}")
    total, passed, failed = map(int, counts[0])
    if total != started or passed != total or failed:
        raise ValueError(f"Plugwright tests started={started} total={total} passed={passed} failed={failed}")
    print(f"Paper 26.3 build 277: {passed} Plugwright tests passed")


if __name__ == "__main__":
    log = Path(sys.argv[1])
    run = log.parents[1]
    crash = os.getenv("ARC_CONTRACT_CRASH_FIXTURE") == "1"
    restarts = sorted((run / "crash-probe-logs").glob("generation-*.log")) if crash else []
    if crash and not restarts:
        raise ValueError("Missing Paper restart logs for the crash profile")
    check(log.read_text(), run.with_name(run.name + "-e2e.log").read_text(),
          profile="--profile" in sys.argv, crash=crash, restarts=restarts)
