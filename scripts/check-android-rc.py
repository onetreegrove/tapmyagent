"""Check the release report without suppressing Gradle's dependency update suggestions."""
from pathlib import Path
import xml.etree.ElementTree as ET

build = Path(__file__).resolve().parents[1] / "android/app/build"
suites = [ET.parse(path).getroot() for path in (build / "test-results/testDebugUnitTest").glob("TEST-*.xml")]
count = sum(int(s.attrib["tests"]) for s in suites)
if not count or any(int(s.attrib[k]) for s in suites for k in ("errors", "failures", "skipped")):
    raise SystemExit("Missing, skipped or failed Android tests")
report = ET.parse(build / "reports/lint-results-release.xml")
updates = {"AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable"}
issues = report.findall("issue")
blockers = [i.attrib["id"] for i in issues if i.attrib["severity"] in ("Fatal", "Error") or
            (i.attrib["severity"] == "Warning" and i.attrib["id"] not in updates)]
if blockers:
    raise SystemExit(f"Review release lint findings: {blockers}")
print(f"{count} Android tests passed, {len(issues)} non-blocking lint findings")
