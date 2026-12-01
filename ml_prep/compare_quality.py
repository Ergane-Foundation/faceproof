#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Compare the frame-quality score on the whole frame vs the face region, on LFW.

For issue #77: Android scores quality on the whole camera frame, so a dark
background lowers the score even when the face itself is well lit. The fix
scores the face box region instead. Before touching Android, this script
checks on LFW whether that change keeps good images passing:

  1. whole-frame:   quality_score(img), the current behaviour.
  2. face-region:    quality_score(face box crop), the same formula on the
                     crop (the crop is resized to 256x256, as scoreQuality
                     does on Android). The box is expanded by a 10% margin
                     on each side and clamped to the frame.
  3. face-native:    quality_score on the crop at its own size, only
                     shrinking when the crop is larger than 256 px, never
                     enlarging it. A face box is often smaller than 256 px,
                     so enlarging it to 256 blurs it and can drop the
                     sharpness part even in good light. This is the
                     behaviour TFLiteEngine.scoreQuality now has, and the
                     one the fix uses.

For each variant it reports the mean and median score, how many images fall
below the default minQuality of 0.5, and how many images that pass whole-frame
would newly fail on the face region (and how many of those the native-size
variant recovers). LFW photos are well-lit, so this mainly checks that good
images do not start failing; whether dim light improves can only be seen on
a phone (see issue #77).

Usage (from the repository root, Python 3.10+):
  python -m venv .venv
  source .venv/bin/activate
  pip install ai-edge-litert pillow numpy
  yarn setup:models
  python ml_prep/compare_quality.py [--limit N]

The first run downloads LFW (about 180 MB, checked by SHA-256) into
ml_prep/.cache/, which git ignores. Results are written to
ml_prep/.cache/quality-comparison/.
"""

from __future__ import annotations

import argparse
import json
import time
from pathlib import Path

import numpy as np
from PIL import Image

from calibrate_threshold import (
    CACHE,
    DEFAULT_MIN_QUALITY,
    MODELS_DIR,
    BlazeFace,
    load_image,
    load_interpreter,
    prepare_lfw,
    quality_score,
    select_dominant,
)

FACE_MARGIN = 0.1  # Fraction of the box width/height added on each side.
QUALITY_SIZE = 256


def face_box_crop(img: Image.Image, box: tuple, margin: float = FACE_MARGIN) -> Image.Image:
    """Crop the face box region, expanded by margin and clamped to the frame.

    box is (nx, ny, nw, nh), normalized to the image. Mirrors the crop the
    Android change applies before calling scoreQuality.
    """
    w, h = img.size
    nx, ny, nw, nh = box
    mx, my = nw * margin, nh * margin
    left = max(0, int((nx - mx) * w))
    top = max(0, int((ny - my) * h))
    right = min(w, int((nx + nw + mx) * w))
    bottom = min(h, int((ny + nh + my) * h))
    return img.crop((left, top, right, bottom))


def quality_score_256(img: Image.Image) -> float:
    """The old behaviour: the same formula on a copy resized to 256x256.

    Kept here only to show why the fix does not do this: enlarging a small
    face crop to 256 px blurs it and drops the sharpness part even in good
    light.
    """
    rgb = np.asarray(img.resize((QUALITY_SIZE, QUALITY_SIZE), Image.BILINEAR), dtype=np.float64)
    luma = 0.299 * rgb[..., 0] + 0.587 * rgb[..., 1] + 0.114 * rgb[..., 2]
    c = luma[1:-1, 1:-1]
    lap = 4 * c - luma[:-2, 1:-1] - luma[2:, 1:-1] - luma[1:-1, :-2] - luma[1:-1, 2:]
    mean_brightness = float(c.mean())
    exposure = 0.2 if (mean_brightness < 40 or mean_brightness > 220) else 1 - abs(mean_brightness - 130) / 130
    variance = float((lap * lap).mean())
    sharpness = variance / (variance + 500)
    return float(min(max(0.5 * sharpness + 0.5 * exposure, 0.0), 1.0))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--limit", type=int, default=0, help="Use only the first N images (quick smoke test)")
    parser.add_argument("--out", type=Path, default=CACHE / "quality-comparison", help="Output folder")
    args = parser.parse_args()

    images_dir, _ = prepare_lfw()
    names = sorted(str(p.relative_to(images_dir)) for p in images_dir.rglob("*.jpg"))
    if args.limit:
        names = names[: args.limit]

    detector = BlazeFace(load_interpreter(MODELS_DIR / "blazeface.tflite"))

    whole, face256, face_native, box_widths = [], [], [], []
    outcome = {"no_face": 0, "multiple_faces": 0}
    start = time.time()
    for i, name in enumerate(names, 1):
        img = load_image(images_dir / name)
        faces = detector.detect(img)
        if len(faces) == 0:
            outcome["no_face"] += 1
            continue
        if len(faces) > 1:
            chosen = select_dominant(faces)
            if chosen is None:
                outcome["multiple_faces"] += 1
                continue
            faces = [chosen]
        box = faces[0][0]
        box_widths.append(box[2] * img.size[0])
        crop = face_box_crop(img, box)
        whole.append(quality_score(img))
        face256.append(quality_score_256(crop))
        face_native.append(quality_score(crop))
        if i % 500 == 0:
            print(f"  {i}/{len(names)} images, {time.time() - start:.0f} s")

    whole = np.array(whole)
    face256 = np.array(face256)
    face_native = np.array(face_native)
    n = len(whole)
    below = lambda a: int((a < DEFAULT_MIN_QUALITY).sum())
    newly_failing_256 = int(((whole >= DEFAULT_MIN_QUALITY) & (face256 < DEFAULT_MIN_QUALITY)).sum())
    newly_failing_native = int(((whole >= DEFAULT_MIN_QUALITY) & (face_native < DEFAULT_MIN_QUALITY)).sum())
    recovered = int(((face256 < DEFAULT_MIN_QUALITY) & (face_native >= DEFAULT_MIN_QUALITY)).sum())

    summary = {
        "dataset": "LFW, all images",
        "images": len(names),
        "images_scored": n,
        "excluded": outcome,
        "face_box_width_px": {
            "mean": float(np.mean(box_widths)),
            "median": float(np.median(box_widths)),
            "below_256": int(sum(1 for w in box_widths if w < QUALITY_SIZE)),
        },
        "whole_frame": {"mean": float(whole.mean()), "median": float(np.median(whole)),
                        "below_0.5": below(whole)},
        "face_region_256": {"mean": float(face256.mean()), "median": float(np.median(face256)),
                            "below_0.5": below(face256)},
        "face_region_native": {"mean": float(face_native.mean()), "median": float(np.median(face_native)),
                               "below_0.5": below(face_native)},
        "pass_whole_fail_face_256": newly_failing_256,
        "pass_whole_fail_face_native": newly_failing_native,
        "fail_face_256_pass_face_native": recovered,
        "min_quality": DEFAULT_MIN_QUALITY,
        "margin": FACE_MARGIN,
        "seconds": round(time.time() - start, 1),
    }
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / "summary.json").write_text(json.dumps(summary, indent=2))

    print("\n=== Quality comparison (LFW) ===")
    print(f"Images scored: {n} of {len(names)} "
          f"({outcome['no_face']} no face, {outcome['multiple_faces']} several faces)")
    print(f"Face box width: mean {np.mean(box_widths):.0f} px, median {np.median(box_widths):.0f} px, "
          f"{sum(1 for w in box_widths if w < QUALITY_SIZE)} of {n} below 256 px")
    for label, arr in (("whole-frame", whole), ("face-region (256)", face256), ("face-region (native)", face_native)):
        print(f"  {label}: mean {arr.mean():.3f}, median {np.median(arr):.3f}, "
              f"below 0.5: {below(arr)} ({below(arr) / n * 100:.1f}%)")
    print(f"Pass whole-frame but fail face-region (256): {newly_failing_256}")
    print(f"Pass whole-frame but fail face-region (native): {newly_failing_native}")
    print(f"Fail face-region (256) but pass face-region (native): {recovered}")
    print(f"Files: {args.out}")
    print("\nLFW photos are well-lit, so this checks good images do not start")
    print("failing. Whether dim light improves can only be seen on a phone.")


if __name__ == "__main__":
    main()
