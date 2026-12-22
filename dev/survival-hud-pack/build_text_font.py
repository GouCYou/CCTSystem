"""Build the inset HUD label font from a Minecraft client's Unifont assets."""

import argparse
import json
from pathlib import Path
from zipfile import ZipFile

from PIL import Image

INSET = 4
GLYPHS_PER_ROW = 64
GLYPHS_PER_SHEET = GLYPHS_PER_ROW * 32


def build(client_jar: Path, unifont_zip: Path) -> None:
    output = Path(__file__).resolve().parent / "assets/nameplates"
    textures = output / "textures/font/yunmeng_hud/text"
    textures.mkdir(parents=True, exist_ok=True)

    providers = [{"type": "reference", "id": "minecraft:include/space"}]
    with ZipFile(client_jar) as client:
        builtins = json.loads(client.read("assets/minecraft/font/include/default.json"))
    for provider in builtins["providers"]:
        if provider["type"] == "bitmap":
            providers.append({**provider, "ascent": provider["ascent"] - INSET})

    with ZipFile(unifont_zip) as unifont:
        source = next(name for name in unifont.namelist() if name.endswith(".hex"))
        (output / "yunmeng-unifont-license.txt").write_bytes(unifont.read("LICENSE.txt"))
        glyphs = []
        for line in unifont.read(source).decode("ascii").splitlines():
            code, bitmap = line.split(":")
            codepoint = int(code, 16)
            if 0x3001 <= codepoint <= 0x30FF or 0x3200 <= codepoint <= 0x9FFF or 0xF900 <= codepoint <= 0xFAFF:
                glyphs.append((chr(codepoint), bytes.fromhex(bitmap)))

    for first in range(0, len(glyphs), GLYPHS_PER_SHEET):
        sheet = glyphs[first:first + GLYPHS_PER_SHEET]
        rows = (len(sheet) + GLYPHS_PER_ROW - 1) // GLYPHS_PER_ROW
        atlas = Image.new("RGBA", (GLYPHS_PER_ROW * 16, rows * 16))
        pixel = atlas.load()
        glyph_rows = [""] * rows
        for index, (character, mask) in enumerate(sheet):
            row, column = divmod(index, GLYPHS_PER_ROW)
            glyph_rows[row] += character
            row_bytes = len(mask) // 16
            for y in range(16):
                for x in range(min(16, row_bytes * 8)):
                    if mask[y * row_bytes + x // 8] & (0x80 >> (x % 8)):
                        pixel[column * 16 + x, row * 16 + y] = (255, 255, 255, 255)
            # Preserve the vanilla fullwidth advance with an alpha below the text shader cutoff.
            if not any(pixel[column * 16 + 15, row * 16 + y][3] for y in range(16)):
                pixel[column * 16 + 15, row * 16] = (255, 255, 255, 1)

        name = f"cjk-{first // GLYPHS_PER_SHEET:02}.png"
        atlas.save(textures / name, optimize=True)
        providers.append({
            "type": "bitmap",
            "file": f"nameplates:font/yunmeng_hud/text/{name}",
            "height": 8,
            "ascent": 7 - INSET,
            "chars": [row.ljust(GLYPHS_PER_ROW, "\0") for row in glyph_rows],
        })

    providers.append({"type": "reference", "id": "minecraft:default"})
    (output / "font/yunmeng_hud_text.json").write_text(
        json.dumps({"providers": providers}, ensure_ascii=True, separators=(",", ":")) + "\n"
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("client_jar", type=Path)
    parser.add_argument("unifont_zip", type=Path)
    args = parser.parse_args()
    build(args.client_jar, args.unifont_zip)
