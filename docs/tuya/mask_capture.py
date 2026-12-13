"""Masque des zones d'une capture avant de la garder pour le guide.

Usage :
    python mask_capture.py entree.jpeg rects.json sortie.jpeg

rects.json : liste de rectangles [[gauche, haut, droite, bas], ...] en pixels,
coordonnees fournies par la page (DOM) pour les elements sensibles.
Les zones sont pixelisees (assez gros pour etre illisibles) puis noircies au centre.
"""

import json
import sys
from pathlib import Path

from PIL import Image, ImageDraw


def mask(source: Path, rects: list, output: Path) -> None:
    image = Image.open(source).convert("RGB")
    scale_x = image.width / RECTS_WIDTH
    scale_y = image.height / RECTS_HEIGHT
    for left, top, right, bottom in rects:
        box = (
            max(0, int(left * scale_x)),
            max(0, int(top * scale_y)),
            min(image.width, int(right * scale_x)),
            min(image.height, int(bottom * scale_y)),
        )
        if box[2] - box[0] < 2 or box[3] - box[1] < 2:
            continue
        region = image.crop(box)
        small = region.resize(
            (max(1, region.width // 16), max(1, region.height // 16)), Image.BILINEAR
        )
        image.paste(small.resize(region.size, Image.NEAREST), box)
        draw = ImageDraw.Draw(image)
        draw.rectangle(box, outline=(20, 20, 20), width=2)
    image.save(output, quality=92)
    print(f"masque : {output} ({len(rects)} zone(s))")


if __name__ == "__main__":
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    data = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
    if isinstance(data, dict):
        RECTS_WIDTH = data.get("width", 1)
        RECTS_HEIGHT = data.get("height", 1)
        rects = data["rects"]
    else:
        RECTS_WIDTH, RECTS_HEIGHT, rects = 1, 1, data
    mask(Path(sys.argv[1]), rects, Path(sys.argv[3]))
