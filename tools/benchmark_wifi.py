"""Run current and pre-change Kotlin controllers against the same video budgets."""
import argparse
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
CONTROLLER = "android/app/src/main/java/dev/openstream/app/stream/AdaptiveBitrateController.kt"


def run(label, source, poll_ms):
    print(label, flush=True)
    with tempfile.TemporaryDirectory() as temp:
        kotlin = Path(temp) / "AdaptiveBitrateController.kt"
        kotlin.write_text(source, encoding="utf-8")
        jar = Path(temp) / "wifi.jar"
        subprocess.run([shutil.which("kotlinc") or "kotlinc", str(kotlin),
                        str(ROOT / "tools/WifiBenchmark.kt"), "-include-runtime", "-d", str(jar)],
                       check=True)
        subprocess.run(["java", "-jar", str(jar), str(poll_ms)], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", help="Git revision with the original 1 Hz controller")
    args = parser.parse_args()
    current = (ROOT / CONTROLLER).read_text(encoding="utf-8")
    if args.baseline:
        old = subprocess.check_output(["git", "show", f"{args.baseline}:{CONTROLLER}"],
                                      cwd=ROOT, text=True, encoding="utf-8")
        # Use the expanded telemetry record for both builds. Leave the old
        # controller code unchanged, including its original bitrate floor.
        marker = "class AdaptiveBitrateController("
        run(args.baseline, current[:current.index(marker)] + old[old.index(marker):], 1000)
    run("working tree", current, 200)
