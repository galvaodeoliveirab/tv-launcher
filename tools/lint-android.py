#!/usr/bin/env python3
"""Offline Android Lint for this project's non-Gradle build. Run ./build.sh first."""
import os
from pathlib import Path
import re
import subprocess
import sys
from xml.etree import ElementTree as ET


def main():
    os.umask(0o077)
    root = Path(__file__).resolve().parents[1]
    app = root / "app"
    classes = root / "out/classes"
    if not (classes / "io/freemytv/HomeActivity.class").is_file():
        sys.exit("Run ./build.sh before lint.")
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        sdk = next((p for p in [Path.home() / "Library/Android/sdk", Path.home() / "Android/Sdk"]
                    if (p / "platforms").is_dir()), None)
    if not sdk:
        sys.exit("Set ANDROID_HOME to the Android SDK.")
    sdk = Path(sdk).resolve()
    lint = sdk / "cmdline-tools/latest/bin/lint"
    platforms = [p for p in (sdk / "platforms").glob("android-*")
                 if re.fullmatch(r"android-\d+", p.name) and (p / "android.jar").is_file()]
    if not lint.is_file() or not platforms:
        sys.exit("Missing Android SDK command-line tools or platform.")
    platform = max(platforms, key=lambda p: int(p.name.split("-")[1]))
    if sys.platform == "darwin" and not os.environ.get("JAVA_HOME"):
        java = sorted(Path.home().glob("Library/Java/jdk-17*/Contents/Home/bin/java"))
        if java:
            os.environ["JAVA_HOME"] = str(java[-1].parents[1])
    out = root / "out/lint"
    (out / "cache").mkdir(parents=True, exist_ok=True)
    project = ET.Element("project")
    for name, folder in [("root", app), ("sdk", sdk), ("cache", out / "cache")]:
        ET.SubElement(project, name, dir=str(folder))
    module = ET.SubElement(project, "module", {"name": "FreeMyTV", "android": "true", "library": "false",
                                              "dir": str(app), "compile-sdk-version": platform.name})
    for tag in ["merged-manifest", "manifest"]:
        ET.SubElement(module, tag, file=str(app / "AndroidManifest.xml"))
    for path in sorted((app / "src").rglob("*.java")):
        ET.SubElement(module, "src", file=str(path))
    ET.SubElement(module, "resource", dir=str(app / "res"))
    ET.SubElement(module, "classes", dir=str(classes))
    ET.SubElement(module, "classpath", dir=str(classes))
    ET.SubElement(module, "classpath", file=str(platform / "android.jar"))
    model, report = out / "project.xml", out / "result.xml"
    ET.ElementTree(project).write(model, encoding="utf-8")
    return subprocess.call([str(lint), "--offline", "--quiet", "--exitcode", "--project", str(model),
                            "--xml", str(report)], cwd=root)


if __name__ == "__main__":
    sys.exit(main())
