"""Write a small, restorable source archive without local build outputs or keys."""
from pathlib import Path
import sys
import zipfile

root = Path(__file__).resolve().parents[1]
out = Path(sys.argv[1] if len(sys.argv) > 1 else "Qingi-2.73-source.zip")
omitted = {r.split()[0] for r in (root / "tools/assets.lock").read_text().splitlines() if r}
include = [
    ".agents", ".github/workflows", ".gitignore", "AGENTS.md", "README.md",
    "CARD-TRIAL.md", "COORDINATE-CHANGES.md", "SCROLL-TRIAL.md",
    "docs", "build.gradle", "settings.gradle", "gradle.properties",
    "gradlew", "gradlew.bat", "gradle/wrapper", "app/build.gradle", "app/src",
    "tools/restore-assets.sh", "tools/setup-android.sh", "tools/pack-source.py", "tools/assets.lock",
]
with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
    for item in include:
        path = root / item
        for file in sorted(path.rglob("*")) if path.is_dir() else [path]:
            name = file.relative_to(root).as_posix()
            if not file.is_file() or name in omitted or file.is_symlink():
                continue
            if file.suffix in {".apk", ".zip", ".jks", ".keystore", ".pem", ".bin", ".spm"}:
                raise ValueError(f"Unexpected file: {name}")
            archive.write(file, "Qingi-2.73/" + name)
print(out, out.stat().st_size, "bytes")
