#!/usr/bin/env python3
"""从 logo-64.png 生成顶栏用的 64×64 扫光动图（logo-anim.webp）。

先跑 Node 侧图标生成，拿到新的 logo-64.png：

    node brand/build-icons.mjs
    python3 brand/build-logo-anim.py

依赖 Pillow（`python3 -c 'import PIL'` 自检）。sharp 不能写多帧 WebP，
所以动图单独放在这里；帧时序对齐旧版：首帧停 1s，扫光 33×20ms，尾帧停 5s。
"""
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw, ImageFilter

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "brand" / "logo-64.png"
OUT = ROOT / "apps" / "web" / "public" / "logo-anim.webp"

SIZE = 64
RADIUS = 14  # 112 / 512 * 64，与 logo.svg 的圆角一致
SWEEP_FRAMES = 33
HOLD_START_MS = 1000
FRAME_MS = 20
HOLD_END_MS = 5000


def main() -> None:
    if not SRC.exists():
        raise SystemExit(f"缺少 {SRC}，先跑 node brand/build-icons.mjs")

    base = Image.open(SRC).convert("RGBA")
    if base.size != (SIZE, SIZE):
        base = base.resize((SIZE, SIZE), Image.LANCZOS)

    # 扫光只落在图标瓷砖内，不扫到透明圆角
    mask = Image.new("L", (SIZE, SIZE), 0)
    ImageDraw.Draw(mask).rounded_rectangle(
        (0, 0, SIZE - 1, SIZE - 1), radius=RADIUS, fill=255
    )

    def shine_frame(t: float) -> Image.Image:
        band = Image.new("RGBA", (SIZE, SIZE), (0, 0, 0, 0))
        x = -20 + t * (SIZE + 40)  # -20 → 84，完整扫过
        ImageDraw.Draw(band).polygon(
            [(x, -8), (x + 12, -8), (x - 52, SIZE + 8), (x - 64, SIZE + 8)],
            fill=(255, 255, 255, 84),
        )
        band = band.filter(ImageFilter.GaussianBlur(1.1))
        band.putalpha(ImageChops.multiply(band.getchannel("A"), mask))
        frame = base.copy()
        frame.alpha_composite(band)
        return frame

    frames = [base.copy()]
    for i in range(SWEEP_FRAMES):
        frames.append(shine_frame(i / (SWEEP_FRAMES - 1)))
    frames.append(base.copy())

    durations = [HOLD_START_MS] + [FRAME_MS] * SWEEP_FRAMES + [HOLD_END_MS]
    frames[0].save(
        OUT,
        save_all=True,
        append_images=frames[1:],
        duration=durations,
        loop=0,
        quality=90,
        method=6,
    )
    print(f"wrote {OUT} ({len(frames)} frames, {OUT.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
