"""生成体云所需的周期噪声纹理（独立实现，不复制其他着色器包的资产）。

- cloud_shape.rg8.bin   128^3 RG8   r = Perlin-Worley 形状, g = Worley billow
- cloud_detail.rgba8.bin 64^3 RGBA8 r = 高频 Worley fbm, gba = 位移用向量噪声
- cloud_cells.rgba8.bin  512^2 RGBA8 r/b/a = 积云大/中/小 cell, g = 平滑 fbm
- cloud_weather.rgba8.bin 512^2 RGBA8 r = 低层覆盖大尺度变化, g = 云种, b/a = 备用

所有纹理按 x 最快、然后 y、最后 z 排列，与 Vulkan 的 bufferImageCopy 线性布局一致。
形状与细节纹理为 u8 归一化，着色器内直接按 0..1 采样。

用法: python3 tools/gen_cloud_noise.py
"""

from __future__ import annotations

import itertools
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "src/main/resources/rtest/cloud"
SEED = 20261118


def lattice(size: int, dim: int) -> list[np.ndarray]:
    axis = (np.arange(size, dtype=np.float32) + 0.5) / size
    return list(reversed(np.meshgrid(*([axis] * dim), indexing="ij")))


def perlin(coords: list[np.ndarray], freq: int, rng: np.random.Generator) -> np.ndarray:
    dim = len(coords)
    grads = rng.normal(size=(freq,) * dim + (dim,)).astype(np.float32)
    grads /= np.linalg.norm(grads, axis=-1, keepdims=True)
    p = [c * freq for c in coords]
    i0 = [np.floor(v).astype(np.int64) for v in p]
    fr = [v - i for v, i in zip(p, i0)]
    fade = [f * f * f * (f * (f * 6.0 - 15.0) + 10.0) for f in fr]
    out = np.zeros_like(coords[0], dtype=np.float32)
    for corner in itertools.product((0, 1), repeat=dim):
        idx = tuple((i0[a] + corner[a]) % freq for a in reversed(range(dim)))
        g = grads[idx]
        dot = sum(g[..., a] * (fr[a] - corner[a]) for a in range(dim))
        w = np.ones_like(out)
        for a in range(dim):
            w *= fade[a] if corner[a] else 1.0 - fade[a]
        out += w * dot
    return out * (1.5 if dim == 3 else 1.414)


def worley(coords: list[np.ndarray], freq: int, rng: np.random.Generator) -> np.ndarray:
    dim = len(coords)
    points = rng.random(size=(freq,) * dim + (dim,)).astype(np.float32)
    p = [c * freq for c in coords]
    i0 = [np.floor(v).astype(np.int64) for v in p]
    fr = [v - i for v, i in zip(p, i0)]
    best = np.full_like(coords[0], 1e9, dtype=np.float32)
    for off in itertools.product((-1, 0, 1), repeat=dim):
        idx = tuple((i0[a] + off[a]) % freq for a in reversed(range(dim)))
        fp = points[idx]
        d2 = sum((off[a] + fp[..., a] - fr[a]) ** 2 for a in range(dim))
        best = np.minimum(best, d2)
    return np.sqrt(best)


def fbm_perlin(coords: list[np.ndarray], base: int, octaves: int, rng: np.random.Generator) -> np.ndarray:
    out = np.zeros_like(coords[0], dtype=np.float32)
    amp, total = 1.0, 0.0
    for k in range(octaves):
        out += amp * perlin(coords, base << k, rng)
        total += amp
        amp *= 0.5
    return out / total


def fbm_worley(coords: list[np.ndarray], base: int, rng: np.random.Generator) -> np.ndarray:
    out = np.zeros_like(coords[0], dtype=np.float32)
    for k, w in enumerate((0.625, 0.25, 0.125)):
        out += w * np.clip(1.0 - worley(coords, base << k, rng), 0.0, 1.0)
    return out


def normalize(x: np.ndarray, lo: float = 0.5, hi: float = 99.5) -> np.ndarray:
    a, b = np.percentile(x, [lo, hi])
    return np.clip((x - a) / (b - a), 0.0, 1.0)


def equalize(x: np.ndarray) -> np.ndarray:
    flat = x.ravel()
    rank = np.empty(flat.size, dtype=np.float64)
    rank[np.argsort(flat, kind="stable")] = np.arange(flat.size)
    return (rank / (flat.size - 1)).reshape(x.shape).astype(np.float32)


def write_u8(name: str, channels: list[np.ndarray]) -> None:
    data = np.stack([np.clip(np.round(c * 255.0), 0, 255).astype(np.uint8) for c in channels], axis=-1)
    path = OUT / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(np.ascontiguousarray(data).tobytes())
    print(f"wrote {path} {data.shape} {path.stat().st_size} bytes")


def gen_shape(rng: np.random.Generator) -> None:
    coords = lattice(128, 3)
    # Perlin-Worley: 低频 Perlin 的团块轮廓，用反相 Worley 的圆润棱边重塑
    perlin_v = fbm_perlin(coords, 4, 3, rng) * 0.5 + 0.5
    worley_v = fbm_worley(coords, 4, rng)
    shaped = normalize(perlin_v * 1.35 - (1.0 - worley_v) * 0.8)
    billow = normalize(fbm_worley(coords, 8, rng))
    write_u8("cloud_shape.rg8.bin", [shaped, billow])


def gen_detail(rng: np.random.Generator) -> None:
    coords = lattice(64, 3)
    erosion = normalize(fbm_worley(coords, 8, rng))
    # 位移用三分量噪声；不需要严格无散度，视觉上只用于打散轮廓
    warp = [normalize(fbm_perlin(coords, 4, 3, rng)) for _ in range(3)]
    write_u8("cloud_detail.rgba8.bin", [erosion] + warp)


def gen_cells(rng: np.random.Generator) -> None:
    coords = lattice(512, 2)
    # 与云层参照尺度对应: 大 6.8 km / 中 3 km / 小 1.7 km 时，一张 512 周期的 cell 纹理
    big = equalize(fbm_worley(coords, 8, rng))
    smooth = equalize(fbm_perlin(coords, 3, 4, rng))
    mid = equalize(fbm_worley(coords, 18, rng))
    fine = equalize(fbm_worley(coords, 32, rng))
    write_u8("cloud_cells.rgba8.bin", [big, smooth, mid, fine])


def gen_weather(rng: np.random.Generator) -> None:
    coords = lattice(512, 2)
    # 25 km 级的天气斑块（覆盖）+ 更慢的云种变化。与 cell 纹理分开，避免同一纹理被两个尺度复用后碎成小块
    cover = equalize(fbm_perlin(coords, 3, 3, rng) * 0.6 + (fbm_worley(coords, 4, rng) * 2.0 - 1.0) * 0.4)
    regime = equalize(fbm_perlin(coords, 5, 2, rng))
    write_u8("cloud_weather.rgba8.bin", [cover, regime, cover, regime])


def main() -> None:
    rng = np.random.default_rng(SEED)
    gen_shape(rng)
    gen_detail(rng)
    gen_cells(rng)
    gen_weather(rng)


if __name__ == "__main__":
    main()
