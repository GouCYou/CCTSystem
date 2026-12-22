import argparse
import json
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


def merge(base: Path, output: Path) -> None:
    if base.resolve() == output.resolve():
        raise ValueError("Use a separate path for the merged pack")

    root = Path(__file__).resolve().parent
    assets = {path.relative_to(root).as_posix(): path for path in (root / "assets").rglob("*") if path.is_file()}
    with ZipFile(base) as original:
        metadata = json.loads(original.read("pack.mcmeta"))
        overlays = metadata.get("overlays")
        if overlays is not None:
            overlays["entries"] = [entry for entry in overlays["entries"] if not entry["directory"].startswith("betterhud_")]
            if not overlays["entries"]:
                del metadata["overlays"]

        with ZipFile(output, "w", ZIP_DEFLATED) as merged:
            for entry in original.infolist():
                name = entry.filename
                if name in assets or name.startswith(("assets/ccthud/", "assets/orbit_hud/", "betterhud_")):
                    continue
                if name == "assets/minecraft/textures/gui/bars.png":
                    continue
                data = (json.dumps(metadata, ensure_ascii=False, indent=2) + "\n").encode("utf-8") if name == "pack.mcmeta" else original.read(entry)
                merged.writestr(entry, data)
            for name, asset in sorted(assets.items()):
                merged.writestr(ZipInfo(name), asset.read_bytes(), compress_type=ZIP_DEFLATED)

    with ZipFile(output) as merged:
        invalid = merged.testzip()
        if invalid is not None:
            raise ValueError(f"Invalid ZIP entry: {invalid}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Merge the native Survival HUD into the existing Minecraft pack")
    parser.add_argument("base", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    merge(args.base, args.output)
