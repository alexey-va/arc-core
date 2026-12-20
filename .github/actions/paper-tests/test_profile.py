"""Run the shipped init script against real Gradle/Jupiter discovery in an isolated project."""

import subprocess
import tempfile
import unittest
from pathlib import Path
from xml.etree import ElementTree

PROFILE = Path(__file__).resolve().with_name("paper263.init.gradle")
WRAPPER = PROFILE.parents[3] / "gradlew"


class PaperProfileTest(unittest.TestCase):
    def test_discovery(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "settings.gradle").write_text("rootProject.name = 'paper-profile-check'\n")
            (root / "build.gradle").write_text("""
                plugins { id 'java' }
                repositories { mavenCentral() }
                dependencies {
                    testImplementation 'org.junit.jupiter:junit-jupiter-api:5.13.4'
                    testRuntimeOnly 'org.junit.jupiter:junit-jupiter-engine:5.13.4'
                    testRuntimeOnly 'org.junit.platform:junit-platform-launcher:1.13.4'
                }
                test { useJUnitPlatform() }
            """)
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
                return subprocess.run(
                    [str(WRAPPER), "--console=plain", "--no-build-cache", "--init-script", str(PROFILE), "test"],
                    cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=180,
                )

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


if __name__ == "__main__":
    unittest.main()
