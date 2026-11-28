#!/usr/bin/env python3
"""Extracts 零雾构想 v5003 LabPBR textures and runs mc_hdr_pathtracer."""

import io
import pathlib
import subprocess
import zipfile
import numpy as np
from PIL import Image

REPO_DIR = pathlib.Path(__file__).resolve().parent.parent
PACK_ZIP = pathlib.Path("/home/aruku/.minecraft/versions/RTest/resourcepacks/!!§r§f§l 零雾构想 v5003 §7- 2025-10-02 §0.zip")
SCENES_DIR = REPO_DIR / "tmp/drt/scenes"
TEX_NAMES = [
    "white_concrete", "red_concrete", "green_concrete", "quartz_block_side", "sea_lantern",
    "gold_block", "emerald_block", "diamond_block", "glowstone", "stone_bricks", "moss_block", "oak_log",
]


def load_img(z, member, mode, size=128):
    with z.open(member) as f:
        return np.asarray(Image.open(io.BytesIO(f.read())).convert(mode).resize((size, size), Image.NEAREST), dtype=np.uint8)


def main():
    SCENES_DIR.mkdir(parents=True, exist_ok=True)
    bin_path = SCENES_DIR / "texpack.bin"
    exe_path = SCENES_DIR / "mc_hdr_pathtracer"
    c_path = REPO_DIR / "tools/mc_hdr_pathtracer.c"

    base_arr, norm_arr, spec_arr = [], [], []
    with zipfile.ZipFile(PACK_ZIP) as z:
        for name in TEX_NAMES:
            base_arr.append(load_img(z, f"assets/minecraft/textures/block/{name}.png", "RGB"))
            norm_arr.append(load_img(z, f"assets/minecraft/textures/block/{name}_n.png", "RGB"))
            spec_arr.append(load_img(z, f"assets/minecraft/textures/block/{name}_s.png", "RGBA"))

    with open(bin_path, "wb") as f:
        f.write(np.stack(base_arr).tobytes())
        f.write(np.stack(norm_arr).tobytes())
        f.write(np.stack(spec_arr).tobytes())

    subprocess.run(["cc", "-O3", "-fopenmp", str(c_path), "-lm", "-o", str(exe_path)], check=True)
    subprocess.run([
        str(exe_path),
        str(bin_path),
        str(SCENES_DIR / "01_mc_cornell_box.hdr"),
        str(SCENES_DIR / "02_mc_outdoor.hdr"),
    ], check=True)
    bin_path.unlink(missing_ok=True)


if __name__ == "__main__":
    main()
