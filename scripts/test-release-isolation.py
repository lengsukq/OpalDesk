"""Exercise the real release shell steps with mock artifacts and a mock gh."""
import itertools
import os
from pathlib import Path
import subprocess
import tempfile
import textwrap

SOURCE = (Path(__file__).resolve().parents[1] / ".github/workflows/build.yml").read_text()


def step(name):
    section = SOURCE.split("      - name: " + name + "\n", 1)[1].split("\n      - name:", 1)[0]
    return textwrap.dedent(section.split("        run: |\n", 1)[1])


COLLECT = step("Collect Release Asset Manifest")
UPLOAD = step("Upload platform assets independently")
GROUPS = {
    "ANDROID": ["dist/android/OpalDesk_v1.0.38.apk", "dist/android/opaldesk.jar"],
    "RECEIVER": ["dist/receiver/OpalCast_v1.0.38.apk"],
    "MACOS": ["dist/macos/OpalCast_v1.0.38-macos.zip"],
    "WINDOWS": ["dist/windows/OpalCast_v1.0.38-windows-x64-setup.exe",
                "dist/windows/OpalCast_v1.0.38-windows-x64.msi"],
}


def main():
    for shell in (COLLECT, UPLOAD, step("Verify release preconditions & tag immutability")):
        subprocess.run(["bash", "-n"], input=shell, text=True, check=True)
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        output = root / "output"
        log = root / "calls"
        env = dict(os.environ, VERSION="1.0.38",
                   APK_NAME=Path(GROUPS["ANDROID"][0]).name,
                   RECEIVER_APK_NAME=Path(GROUPS["RECEIVER"][0]).name,
                   MACOS_ARCHIVE=Path(GROUPS["MACOS"][0]).name,
                   WIN_SETUP=Path(GROUPS["WINDOWS"][0]).name,
                   WIN_MSI=Path(GROUPS["WINDOWS"][1]).name,
                   GITHUB_OUTPUT=str(output), GITHUB_STEP_SUMMARY=str(root / "summary"),
                   TAG="v1.0.38", GITHUB_REPOSITORY="test/repo")

        def run(shell, **overrides):
            return subprocess.run(["bash", "-e", "-o", "pipefail", "-c", shell],
                                  cwd=root, env=dict(env, **overrides),
                                  capture_output=True, text=True)

        files = [f for group in GROUPS.values() for f in group]
        for name in files:
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("test")
        manifest = root / "dist/release-assets.txt"
        for bits in itertools.product((0, 1), repeat=4):
            result = run(COLLECT, **{"HAS_" + k: str(v) for k, v in zip(GROUPS, bits)})
            assert (result.returncode == 0) == any(bits), (bits, result.stderr)
            expected = [f for k, bit in zip(GROUPS, bits) if bit for f in GROUPS[k]]
            assert manifest.read_text().splitlines() == expected, bits
        print("PASS: all 16 platform success/failure combinations")
        env.update({"HAS_" + k: "1" for k in GROUPS})
        for missing in (GROUPS["ANDROID"][1], GROUPS["WINDOWS"][1]):
            (root / missing).unlink()
            assert run(COLLECT).returncode == 0
            assert manifest.read_text().splitlines() == [
                f for group in GROUPS.values() if missing not in group for f in group
            ]
            (root / missing).write_text("test")
        print("PASS: missing Android JAR or Windows MSI excludes only affected platform")
        assert run(COLLECT, APK_NAME="OpalDesk_v1.0.38-unsigned.apk").returncode == 0
        assert manifest.read_text().splitlines() == files[2:]
        print("PASS: unsigned APK excluded without blocking other platforms")
        portable_name = "OpalCast_v1.0.38-windows-x64-portable.zip"
        portable = root / "dist/windows" / portable_name
        portable.write_text("test")
        assert run(COLLECT, WIN_PORTABLE=portable_name).returncode == 0
        assert manifest.read_text().splitlines() == files + [str(portable.relative_to(root))]
        portable.unlink()
        assert run(COLLECT, WIN_PORTABLE=portable_name).returncode == 0
        assert manifest.read_text().splitlines() == files
        assert run(COLLECT, WIN_PORTABLE="unexpected.zip").returncode == 0
        assert manifest.read_text().splitlines() == files
        print("PASS: portable archive included independently; missing or unexpected portable does not block installers")
        assert run(COLLECT).returncode == 0
        mock = root / "gh"
        mock.write_text('#!/bin/bash\nprintf "%s\\n" "$4" >> "$MOCK_LOG"\n[[ "$4" != "$MOCK_FAIL" ]]\n')
        mock.chmod(0o755)
        for fail in files:
            log.write_text("")
            output.write_text("")
            result = run(UPLOAD, PATH=str(root) + ":" + env["PATH"],
                         MOCK_LOG=str(log), MOCK_FAIL=fail)
            assert result.returncode == 1, (fail, result.stderr)
            assert log.read_text().splitlines() == files, fail
            assert ("android_published=true" in output.read_text()) == (fail not in GROUPS["ANDROID"])
        print("PASS: all six individual upload failures still attempt remaining assets")


if __name__ == "__main__":
    main()
