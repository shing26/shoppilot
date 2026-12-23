"""Compose sample-vs-implementation side-by-side evidence for item 262."""

from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parents[2]
SAMPLES = ROOT / "docs" / "design-samples"
OUT = Path(__file__).resolve().parent
SHOTS = OUT / "shots"

PAGES = [
    ("home", "sample-aftercare-home.png", "impl-home.png"),
    ("buyer", "sample-aftercare-buyer.png", "impl-buyer.png"),
    ("queue", "sample-aftercare-queue.png", "impl-queue.png"),
    ("refunds", "sample-aftercare-refunds.png", "impl-refunds.png"),
    ("conversations", "sample-aftercare-conversations.png", "impl-conversations.png"),
    ("knowledge", "sample-aftercare-knowledge.png", "impl-knowledge.png"),
    ("quality", "sample-aftercare-quality.png", "impl-quality.png"),
    ("state", "sample-aftercare-state.png", "impl-state.png"),
]


def side_by_side(left: Image.Image, right: Image.Image) -> Image.Image:
    canvas = Image.new("RGB", (left.width + right.width, max(left.height, right.height)), "#ffffff")
    canvas.paste(left, (0, 0))
    canvas.paste(right, (left.width, 0))
    return canvas


def main() -> None:
    for key, sample_name, impl_name in PAGES:
        sample = Image.open(SAMPLES / sample_name).convert("RGB")
        impl = Image.open(SHOTS / impl_name).convert("RGB")
        side_by_side(sample, impl).save(OUT / f"side-by-side-{key}.png")
        print("wrote", f"side-by-side-{key}.png", sample.size, impl.size)

if __name__ == "__main__":
    main()
