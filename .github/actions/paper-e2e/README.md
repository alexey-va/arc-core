# Paper 26.3 test fixtures

Use Java 25 and the same arc-core revision locally as in the consumer workflow.
`prepare.sh` verifies pinned JARs in `build/paper-e2e`, including cache hits.
Set `PAPER_E2E_ARC=false` for ArcCore and PacketEvents alone, or
`PAPER_E2E_PAPER_ONLY=true` to stage only the server for a standalone probe.

For Plugwright 2.0.4 set `testsDir` to `layout.buildDirectory.dir("paper-client/e2e")`.
Keep the scenarios in `src/test/e2e`. Run from the consumer root with port
25565 free and the fixture restricted to loopback.

```bash
fixture="$PWD/../arc-core/.github/actions/paper-e2e"
bash "$fixture/prepare.sh"
bash "$fixture/run.sh" build/plugwright --shared-client plugwrightTest
```

The runner stages the suite with the shared npm lock under the same Gradle
module as the server. `--shared-client=e2e-host` selects the host suite.
Every discovered spec must execute at least one test. The runner compares
the file and scenario counts with Plugwright’s report, including unfiltered
runs. Only `--profile` permits file selection and every requested file must
run. Name filters, plugin linkage errors and failed scenarios fail CI.

For a server-only check, stage the test plugin and its providers under
`build/paper-test/plugins`. Run `python3 "$PAPER_PROBE_RUN" --marker '[Plugin] CHECK_OK'`.
The test plugin must guard on `arc.paperProbe`, log that exact message once
at INFO after its assertions, then stop Paper. The probe preserves
`build/paper-test/console.log`. For persistence checks, import `probe` from the
action directory and call `probe.run(marker, after_stop=check)`. The callback
receives the temporary server path and the verified Paper log after shutdown,
before the test world is removed.
The pinned PacketEvents plugin always contacts GitHub on startup. A 403
from its own release lookup is reported separately. Other probe exceptions,
server errors and missing or duplicate success markers still fail the run.

The inventory replay exercises the installed Mineflayer handler. When updating
its pin, run the replay without the slot guard first. Remove the guard once
body and saddle updates no longer overwrite the player's hotbar.
