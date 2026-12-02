"""Regenerate the offline Android model catalog from a local upstream checkout."""

import argparse
from io import BytesIO
import json
from pathlib import Path
import subprocess
import tomllib
from zipfile import ZipFile


OUTPUT = Path(__file__).resolve().parents[1] / "lsposed-module/app/src/main/assets/device-catalog"
FIELDS = ("manufacturer", "brand", "model", "marketname", "device")


def read_profiles(source: ZipFile) -> list[list[str]]:
    profiles = []
    for name in sorted(source.namelist()):
        if not name.startswith("templates/") or not name.endswith(".toml"):
            continue
        definitions = tomllib.loads(source.read(name).decode("utf-8-sig"))["templates"]
        for definition in definitions.values():
            values = [definition.get(field, "").strip() for field in FIELDS]
            if not all(values[:3]) or any(value and not value.isprintable() for value in values):
                raise ValueError(f"Invalid model information in {name}")
            if "apple" in (values[0].casefold(), values[1].casefold()):
                continue
            profiles.append(values)
    if not profiles:
        raise ValueError("No model records found")
    profiles.sort(key=lambda row: tuple(row[index].casefold() for index in (1, 3, 2, 4, 0)))
    return profiles


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkout", type=Path)
    args = parser.parse_args()
    revision = subprocess.check_output(
        ["git", "-C", args.checkout, "rev-parse", "HEAD"], text=True
    ).strip()
    archive = subprocess.check_output(
        ["git", "-C", args.checkout, "archive", "--format=zip", revision, "templates", "LICENSE-MIT"]
    )
    with ZipFile(BytesIO(archive)) as source:
        profiles = read_profiles(source)
        license_bytes = source.read("LICENSE-MIT")
    OUTPUT.mkdir(parents=True, exist_ok=True)
    with (OUTPUT / "catalog.json").open("w", encoding="utf-8", newline="\n") as catalog:
        catalog.write('{"schema": 1, "source_revision": ' + json.dumps(revision) + ', "profiles": [\n')
        catalog.write(",\n".join("  " + json.dumps(profile, ensure_ascii=False) for profile in profiles))
        catalog.write("\n]}\n")
    (OUTPUT / "LICENSE-MIT").write_bytes(license_bytes.replace(b"\r\n", b"\n"))
    print(f"Imported {len(profiles)} records from {revision}")


if __name__ == "__main__":
    main()
