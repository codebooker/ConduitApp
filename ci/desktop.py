"""Compile each desktop's Java sources independently into a disposable directory."""
from pathlib import Path
import os
import re
import shutil
import subprocess
import sys
import tempfile

platform = sys.argv[1]
assert platform in ("macos", "windows")
with tempfile.TemporaryDirectory() as tmp:
    work = Path(tmp)
    # prepare.py checks Maven hashes and copies resources relative to the project.
    for folder in ("android", "windows", "ios"):
        (work / folder).symlink_to(Path(folder).resolve(), target_is_directory=True)
    project = work / "macos"
    project.mkdir()
    shutil.copy("macos/VERSION", project)
    subprocess.run([sys.executable, Path("macos/prepare.py").resolve()], cwd=project, check=True)
    build = project / "build"
    classes = build / "classes"
    if platform == "macos":
        files = list(Path("macos/src").glob("*.java")) + [Path("android/src/SpeechEQ.java"),Path("android/src/DigiQsl.java"),Path("windows/DigiPanel.java")]
    else:
        # Follow the desktop source overlay in windows/build.ps1.
        package = work / "src/local/relay/voice"
        package.mkdir(parents=True)
        for source in Path("android/src").glob("*.java"):
            if not re.search(r"^import android|android\.os\.", source.read_text(), re.M):
                shutil.copy(source, package)
        wrl = Path("android/src/WrlApi.java").read_text()
        (package / "WrlApi.java").write_text(wrl.replace("android.os.SystemClock.elapsedRealtime()", "Master.now()"))
        for folder in ("windows/radio", "windows"):
            for source in Path(folder).glob("*.java"):
                shutil.copy(source, package)
        stats = Path("android/src/AslDirectory.java").read_text()
        script = Path("windows/build.ps1").read_text().replace(").Replace(", ")$stats.Replace(")
        for old, new in re.findall(r"\$stats\.Replace\('([^']*)','([^']*)'\)", script):
            stats = stats.replace(old, new)
        (package / "AslStats.java").write_text(stats)
        files = [package / (name + ".java") for name in ("Master","YsfVoice","Press","PcmFilter")]
        files.extend(Path("windows").glob("*.java"))
    jars = str(build / "jars/*")
    subprocess.run(["javac", "-encoding", "UTF-8", "-cp", jars, "-sourcepath", work / "src",
                    "-d", classes, *files, "ci/DesktopControls.java", "ci/DmrPingTest.java", "ci/DigiQslTest.java",
                    "windows/tests/CallerTest.java"], check=True)
    for test in ("DmrPingTest", "CallerTest", "DigiQslTest"):
        subprocess.run(["java", "-ea", "-Djava.util.prefs.userRoot=" + tmp,
                        "-cp", str(classes) + os.pathsep + jars,
                        "local.relay.voice." + test], check=True, timeout=15)
    subprocess.run(["java", "-ea", "-Dconduit.layoutTest=true", "-Dflatlaf.useNativeLibrary=false",
                    "-Djava.util.prefs.userRoot=" + tmp, "-cp", str(classes) + os.pathsep + jars,
                    "local.relay.voice.DesktopControls"], check=True, timeout=45)
