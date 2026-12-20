"""Run the shipped init script against real Gradle/Jupiter discovery in an isolated project."""

import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from xml.etree import ElementTree

PROFILE = Path(__file__).resolve().with_name("paper263.init.gradle")
WRAPPER = PROFILE.parents[3] / "gradlew"


JAVA_PROJECT = """
    apply plugin: 'java'
    repositories { mavenCentral() }
    dependencies {
        testImplementation 'org.junit.jupiter:junit-jupiter-api:5.13.4'
        testRuntimeOnly 'org.junit.jupiter:junit-jupiter-engine:5.13.4'
        testRuntimeOnly 'org.junit.platform:junit-platform-launcher:1.13.4'
    }
    test { useJUnitPlatform() }
"""


def gradle(root, *args, **env):
    return subprocess.run(
        [str(WRAPPER), "--console=plain", "--init-script", str(PROFILE), *args],
        cwd=root, env={**os.environ, **env}, stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT, text=True, timeout=180,
    )


class PaperProfileTest(unittest.TestCase):
    def test_discovery(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "settings.gradle").write_text("rootProject.name = 'paper-profile-check'\n")
            (root / "build.gradle").write_text(JAVA_PROJECT)
            main = root / "src/main/java/example"
            tests = root / "src/test/java/example"
            main.mkdir(parents=True)
            tests.mkdir(parents=True)
            (main / "Bounds.java").write_text("package example; public class Bounds {}")
            test_file = tests / "BoundsTest.java"
            source = """package example;
                import org.junit.jupiter.api.*;
                class BoundsTest {
                    @Test void visible() { new Bounds(); }
                    @TestFactory DynamicTest[] generated() {
                        return new DynamicTest[]{DynamicTest.dynamicTest("generated", () -> new Bounds())};
                    }
                    %s
                }
            """

            def run():
                return gradle(root, "--no-build-cache", "test")

            test_file.write_text(source % "")
            valid = run()
            self.assertEqual(valid.returncode, 0, valid.stdout)
            report = ElementTree.parse(root / "build/test-results/test/TEST-example.BoundsTest.xml")
            self.assertEqual({case.get("name") for case in report.findall("testcase")}, {"visible()", "generated"})

            test_file.write_text(source % '@Test int missing() { throw new AssertionError("not run"); }')
            hidden = run()
            self.assertNotEqual(hidden.returncode, 0, hidden.stdout)
            self.assertIn("JUnit test must return void: example.BoundsTest.missing", hidden.stdout)

            test_file.write_text(source % "")
            (tests / "Bounds.java").write_text("package example; class Bounds {}")
            shadowed = run()
            self.assertNotEqual(shadowed.returncode, 0, shadowed.stdout)
            self.assertIn("Test class shadows production: example/Bounds.class", shadowed.stdout)

    def test_each_storage_module_must_run_again_even_with_cached_compilation(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "settings.gradle").write_text("""
                rootProject.name = 'storage-profile-check'
                include 'first', 'second'
                buildCache { local { directory = new File(rootDir, 'cache') } }
            """)
            storage = JAVA_PROJECT + """
                tasks.register('integrationTest', Test) {
                    testClassesDirs = sourceSets.test.output.classesDirs
                    classpath = sourceSets.test.runtimeClasspath
                    useJUnitPlatform()
                }
            """
            # A local JUnit witness exercises Gradle discovery without a database.
            sample = """package example;
                import java.nio.file.*;
                import org.junit.jupiter.api.*;
                class Probe {
                    @Test void invoked() throws Exception {
                        Files.writeString(Path.of("runs"), "x", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    }
                }
            """
            for module in ("first", "second"):
                tests = root / module / "src/test/java/example"
                tests.mkdir(parents=True)
                (root / module / "build.gradle").write_text(storage)
                (tests / "Probe.java").write_text(sample)

            def run():
                return gradle(root, "--build-cache", "--continue", "clean", "integrationTest")

            for expected in ("x", "xx"):
                result = run()
                self.assertEqual(result.returncode, 0, result.stdout)
                for module in ("first", "second"):
                    self.assertEqual((root / module / "runs").read_text(), expected)
            self.assertIn(":second:compileTestJava FROM-CACHE", result.stdout)

            # The first module still contributes a valid report.
            second = root / "second/src/test/java/example/Probe.java"
            second.unlink()
            missing = run()
            self.assertNotEqual(missing.returncode, 0, missing.stdout)
            self.assertIn("No integration test cases executed for :second:integrationTest", missing.stdout)
            self.assertEqual((root / "first/runs").read_text(), "xxx")

            # The first module has stale XML. The second may skip the unit case only.
            (root / "first/build.gradle").write_text(storage + "\nintegrationTest.enabled = false\n")
            second.write_text(sample.replace("@Test void", "@Test @Disabled void"))
            skipped = gradle(
                root, "--continue", ":first:integrationTest", ":second:test", ":second:integrationTest",
                PAPER_EXTERNAL_TEST_SUITES="example.Probe",
            )
            self.assertNotEqual(skipped.returncode, 0, skipped.stdout)
            self.assertIn("No integration test cases executed for :first:integrationTest", skipped.stdout)
            self.assertNotIn(":second:test FAILED", skipped.stdout)
            self.assertIn("Unexpected skipped Paper tests", skipped.stdout)
            self.assertIn(":second:integrationTest FAILED", skipped.stdout)


if __name__ == "__main__":
    unittest.main()
