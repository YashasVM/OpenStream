"""Run current and pre-change Kotlin controllers against the same video budgets."""
import argparse
from pathlib import Path
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
CONTROLLER = "android/app/src/main/java/dev/openstream/app/stream/AdaptiveBitrateController.kt"


def run(label, source):
    print(label, flush=True)
    with tempfile.TemporaryDirectory() as temp:
        kotlin = Path(temp) / "AdaptiveBitrateController.kt"
        kotlin.write_text(source, encoding="utf-8")
        jar = Path(temp) / "wifi.jar"
        subprocess.run([shutil.which("kotlinc") or "kotlinc", str(kotlin),
                        str(ROOT / "tools/WifiBenchmark.kt"), "-include-runtime", "-d", str(jar)],
                       check=True)
        subprocess.run(["java", "-jar", str(jar)], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", help="Git revision with the 250 ms adaptive controller")
    args = parser.parse_args()
    current = (ROOT / CONTROLLER).read_text(encoding="utf-8")
    if args.baseline:
        old = subprocess.check_output(["git", "show", f"{args.baseline}:{CONTROLLER}"],
                                      cwd=ROOT, text=True, encoding="utf-8")
        run(args.baseline, old)
    run("working tree", current)
