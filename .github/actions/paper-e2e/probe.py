"""Run a staged test-only Paper plugin in a fresh loopback world."""
import argparse
import os
import re
import shutil
import subprocess
import tempfile
from pathlib import Path

from check import check_server


def verify(log, marker, console=""):
    check_server(log, console)
    messages = [line.partition("/INFO]: ")[2] for line in log.splitlines()]
    if not marker.strip() or messages.count(marker) != 1:
        raise ValueError(f"Expected one successful probe marker: {marker!r}")
    error = re.search(r"[/ ](?:ERROR|FATAL)\]|[\w.]+(?:Exception|Error):", log + "\n" + console)
    if error:
        raise ValueError(f"Paper probe reported an error: {error.group()}")


def run(marker, after_stop=None):
    build = Path("build").resolve()
    root = build / "paper-test"
    console = root / "console.log"
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java"
    with tempfile.TemporaryDirectory(dir=root, prefix="run-") as tmp:
        server = Path(tmp)
        shutil.copytree(root / "plugins", server / "plugins")
        (server / "server.properties").write_text("""server-ip=127.0.0.1
server-port=0
level-name=probe
level-type=minecraft:flat
generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}]}
generate-structures=false
view-distance=3
simulation-distance=3
allow-nether=false
""")
        try:
            with console.open("w") as log:
                subprocess.run([java, "-XX:ActiveProcessorCount=2", "-Xmx2G", "-Dcom.mojang.eula.agree=true",
                                "-Darc.paperProbe=true", "-jar", str(build / "paper-e2e/paper.jar"), "--nogui", "--nojline"],
                               cwd=server, stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT,
                               timeout=240, check=True)
            paper = (server / "logs/latest.log").read_text()
            verify(paper, marker, console.read_text(errors="replace"))
            if after_stop is not None:
                after_stop(server, paper)
        except Exception:
            print("\n".join(console.read_text(errors="replace").splitlines()[-100:]))
            raise
        print(f"Paper 26.3 build 277: {marker}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--marker", required=True, help="Unique success line logged by the test plugin")
    run(parser.parse_args().marker)
