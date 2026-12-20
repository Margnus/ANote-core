#!/usr/bin/env python3
"""Independently verify the two real-system M3 composite PDF artifacts.

Run with:
  uv run --with pypdf --with pillow python tools/verify_pdf_m3_exports.py ...

The checker deliberately uses pypdf/Pillow rather than the app's PDF renderer.
It validates structure, source-page order from fixture corner markers, and the
saved normalized ink bounding box in the flattened page image.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import platform as host_platform
import shutil
from datetime import datetime, timezone
from importlib.metadata import version
from pathlib import Path

from pypdf import PdfReader
from pypdf.generic import ContentStream

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "android-app/src/androidTest/assets/pdf/crop-rotations.pdf"
RECIPE = ROOT / "fixtures/pdf/recipe.json"
EXPECTED_SELECTION = [1, 2, 3]  # zero-based source pages for input 4,2-3,2
MARKER_NAMES = ["red", "green", "blue", "magenta"]
PAINT_OPERATORS = {"S", "s", "f", "F", "f*", "B", "B*", "b", "b*"}
TEXT_OPERATORS = {"Tj", "TJ", "'", '"'}


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def copy_evidence(source: Path, destination: Path) -> None:
    if source.resolve() != destination.resolve():
        shutil.copy2(source, destination)


def corner(x: float, y: float, width: float, height: float) -> tuple[str, str]:
    return ("L" if x < width / 2 else "R", "T" if y < height / 2 else "B")


def expected_signatures(recipe: dict) -> dict[int, list[tuple[str, str]]]:
    signatures = {}
    for index, page in enumerate(recipe["expected_pages"]):
        signatures[index] = [
            corner(x, y, page["width"], page["height"])
            for x, y in page["marker_xy"]
        ]
    return signatures


def update_box(boxes: dict, name: str, x: int, y: int) -> None:
    if name not in boxes:
        boxes[name] = [x, y, x, y, 1]
        return
    box = boxes[name]
    box[0] = min(box[0], x)
    box[1] = min(box[1], y)
    box[2] = max(box[2], x)
    box[3] = max(box[3], y)
    box[4] += 1


def inspect_pixels(image, points: list[list[float]], stroke_width: float,
                   signatures: dict[int, list[tuple[str, str]]], source_index: int,
                   annotated: bool) -> dict:
    rgb = image.convert("RGB")
    width, height = rgb.size
    marker_targets = {
        "red": (255, 0, 0),
        "green": (0, 255, 0),
        "blue": (0, 0, 255),
        "magenta": (255, 0, 255),
    }
    boxes: dict[str, list[int]] = {}
    ink_box = None
    ink_count = 0
    for y in range(height):
        for x in range(width):
            r, g, b = rgb.getpixel((x, y))
            for name, target in marker_targets.items():
                if max(abs(r - target[0]), abs(g - target[1]), abs(b - target[2])) <= 18:
                    update_box(boxes, name, x, y)
                    break
            # Pure-blue fixture markers have r == g. Requiring a red/green
            # separation excludes their antialiased edges from the ink mask.
            if r < 120 and 40 < g < 160 and b > 120 and g >= r + 20 and b >= g + 60:
                ink_count += 1
                if ink_box is None:
                    ink_box = [x, y, x, y]
                else:
                    ink_box[0] = min(ink_box[0], x)
                    ink_box[1] = min(ink_box[1], y)
                    ink_box[2] = max(ink_box[2], x)
                    ink_box[3] = max(ink_box[3], y)

    missing = [name for name in MARKER_NAMES if name not in boxes or boxes[name][4] < 100]
    assert not missing, f"source {source_index + 1}: missing color markers {missing}"
    observed_signature = []
    marker_details = {}
    for name in MARKER_NAMES:
        x0, y0, x1, y1, count = boxes[name]
        center_x = (x0 + x1) / 2
        center_y = (y0 + y1) / 2
        observed_signature.append(corner(center_x, center_y, width, height))
        marker_details[name] = {"pixels": count, "bbox": [x0, y0, x1, y1]}
    matches = [index for index, signature in signatures.items() if signature == observed_signature]
    assert matches == [source_index], (
        f"page order mismatch: expected source {source_index + 1}, "
        f"corner signature matches {[index + 1 for index in matches]}")

    result = {
        "source_page": source_index + 1,
        "image_pixels": [width, height],
        "marker_corners": observed_signature,
        "markers": marker_details,
        "ink_pixels": ink_count,
        "ink_bbox": ink_box,
    }
    if annotated:
        assert len(points) >= 2, "saved stroke has too few points"
        assert ink_count >= 100 and ink_box is not None, "saved ink is missing from flattened export"
        half_width = stroke_width * min(width, height) / 2
        expected = [
            min(point[0] for point in points) * width - half_width,
            min(point[1] for point in points) * height - half_width,
            max(point[0] for point in points) * width + half_width,
            max(point[1] for point in points) * height + half_width,
        ]
        tolerance = 4.0
        differences = [
            abs(ink_box[0] - expected[0]), abs(ink_box[1] - expected[1]),
            abs(ink_box[2] - expected[2]), abs(ink_box[3] - expected[3]),
        ]
        assert max(differences) <= tolerance, (
            f"ink bbox {ink_box} does not match saved points; expected {expected}, "
            f"differences {differences}")
        result.update({
            "saved_point_count": len(points),
            "saved_stroke_width": stroke_width,
            "expected_ink_bbox_pixels": [round(value, 3) for value in expected],
            "bbox_error_pixels": [round(value, 3) for value in differences],
            "ink_position_matches_saved_geometry": True,
        })
    else:
        assert ink_count <= 20, f"unexpected ink-like pixels on source page {source_index + 1}"
        result["ink_absent"] = True
    return result


def verify_pdf(path: Path, annotation: dict, recipe: dict, quality: str | None = None) -> dict:
    quality_scales = {"standard": 1.5, "high": 2.0}
    expected_scale = quality_scales.get(quality) if quality else None
    reader = PdfReader(path, strict=True)
    assert not reader.is_encrypted, "export must not be encrypted"
    assert len(reader.pages) == len(EXPECTED_SELECTION) == 3
    annotated_page = annotation["pages"][0]
    points = annotated_page["strokes"][0]["points"]
    stroke_width = annotated_page["strokes"][0].get("width", 0.012)
    signatures = expected_signatures(recipe)
    pages = []
    for output_index, (page, source_index) in enumerate(zip(reader.pages, EXPECTED_SELECTION)):
        assert page.get("/Annots") in (None, []), "formal PDF annotation objects remain"
        text = (page.extract_text() or "").strip()
        assert not text, f"exported page contains searchable/extractable text: {text!r}"
        images = page.images
        assert len(images) == 1, f"expected one flattened page image, got {len(images)}"
        raster_size = list(images[0].image.size)
        expected_raster_size = None
        if expected_scale is not None:
            expected_raster_size = [
                math.ceil(float(page.mediabox.width) * expected_scale),
                math.ceil(float(page.mediabox.height) * expected_scale),
            ]
            assert raster_size == expected_raster_size, (
                f"{quality} raster size mismatch on output page {output_index + 1}: "
                f"{raster_size} != {expected_raster_size}")
        contents = ContentStream(page.get_contents(), page.pdf)
        operators = [operation for _, operation in contents.operations]
        painted = sorted({operation.decode("latin1") for operation in operators
                          if operation in PAINT_OPERATORS})
        text_ops = sorted({operation.decode("latin1") for operation in operators
                           if operation in TEXT_OPERATORS})
        assert not painted, f"vector paint operators remain: {painted}"
        assert not text_ops, f"text operators remain: {text_ops}"
        pixel_result = inspect_pixels(
            images[0].image, points, stroke_width, signatures, source_index,
            annotated=(source_index == annotated_page["page_index"]))
        media_box = [float(value) for value in page.mediabox]
        pages.append({
            "output_page": output_index + 1,
            "media_box": media_box,
            "rotation": page.get("/Rotate"),
            "text_characters": len(text),
            "formal_annotation_count": len(page.get("/Annots") or []),
            "embedded_image_count": len(images),
            "expected_raster_pixels_for_quality": expected_raster_size,
            "vector_paint_operators": painted,
            "text_operators": text_ops,
            **pixel_result,
        })
    return {
        "path": path.name,
        "sha256": sha256(path),
        "bytes": path.stat().st_size,
        "opens_with_pypdf_strict": True,
        "encrypted": False,
        "page_count": len(reader.pages),
        "source_pages_in_output_order": [index + 1 for index in EXPECTED_SELECTION],
        "requested_quality": quality,
        "requested_raster_scale": expected_scale,
        "raster_dimensions_match_quality": None if expected_scale is None else True,
        "pages": pages,
    }


def load_annotation(path: Path, source_sha256: str) -> dict:
    annotation = json.loads(path.read_text(encoding="utf-8"))
    assert annotation["schema"] == 1
    assert annotation["source_sha256"] == source_sha256
    assert annotation["page_count"] == 4
    pages = annotation["pages"]
    assert len(pages) == 1 and pages[0]["page_index"] == 1
    assert len(pages[0]["strokes"]) == 1
    assert len(pages[0]["strokes"][0]["points"]) >= 2
    return annotation


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--android-pdf", type=Path, required=True)
    parser.add_argument("--android-annotations", type=Path, required=True)
    parser.add_argument("--ios-pdf", type=Path, required=True)
    parser.add_argument("--ios-annotations", type=Path, required=True)
    parser.add_argument("--ios-cancelled", type=Path,
                        help="cancelled iOS save path; no file with this name prefix may exist")
    parser.add_argument("--ios-source", type=Path,
                        help="iOS private PDF copy; verify its SHA-256 still matches the fixture")
    parser.add_argument("--android-quality", choices=("standard", "high"),
                        help="assert each embedded image is 1.5x/2.0x its output page points")
    parser.add_argument("--ios-quality", choices=("standard", "high"),
                        help="assert each embedded image is 1.5x/2.0x its output page points")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()

    source_sha256 = sha256(SOURCE)
    assert source_sha256 == "8c29b75c713114288652cbd9afe54a65fc82865543e8d5fd81d3bf8a737aa9ee"
    recipe = json.loads(RECIPE.read_text(encoding="utf-8"))
    annotations = {
        "android": load_annotation(args.android_annotations, source_sha256),
        "ios": load_annotation(args.ios_annotations, source_sha256),
    }
    artifacts = {
        "android": verify_pdf(args.android_pdf, annotations["android"], recipe,
                              args.android_quality),
        "ios": verify_pdf(args.ios_pdf, annotations["ios"], recipe, args.ios_quality),
    }

    ios_source = None
    if args.ios_source:
        ios_source_sha256 = sha256(args.ios_source)
        assert ios_source_sha256 == source_sha256, "iOS private PDF copy changed during export"
        ios_source = {
            "path": args.ios_source.name,
            "sha256": ios_source_sha256,
            "unchanged": True,
        }

    cancelled = None
    if args.ios_cancelled:
        matching = sorted(path.name for path in args.ios_cancelled.parent.glob(args.ios_cancelled.name + "*"))
        assert not matching, f"cancelled iOS export left files: {matching}"
        cancelled = {
            "expected_path": str(args.ios_cancelled),
            "matching_files": matching,
            "without_file": True,
        }

    args.output.mkdir(parents=True, exist_ok=True)
    copied = {}
    for platform, pdf_path, annotation_path in (
        ("android", args.android_pdf, args.android_annotations),
        ("ios", args.ios_pdf, args.ios_annotations),
    ):
        pdf_destination = args.output / f"{platform}-composite.pdf"
        annotation_destination = args.output / f"{platform}-annotations.json"
        copy_evidence(pdf_path, pdf_destination)
        copy_evidence(annotation_path, annotation_destination)
        copied[platform] = {
            "pdf": pdf_destination.name,
            "annotations": annotation_destination.name,
            "annotations_sha256": sha256(annotation_destination),
        }

    report = {
        "schema": "pdf-m3-independent-export-verification-1",
        "status": "passed",
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "source_fixture": SOURCE.relative_to(ROOT).as_posix(),
        "source_sha256": source_sha256,
        "range_input": "4,2-3,2",
        "source_pages": [2, 3, 4],
        "independent_parser": {
            "pypdf": version("pypdf"),
            "pillow": version("pillow"),
            "python": host_platform.python_version(),
            "machine": host_platform.platform(),
        },
        "artifacts": artifacts,
        "evidence_files": copied,
        "ios_private_source": ios_source,
        "ios_cancelled_export": cancelled,
        "scope": ("Independent pypdf/Pillow checks of real Android SAF and iOS Files exports: "
                  "strict opening, three-page source order, no text or formal annotations, one "
                  "flattened image per page, saved-ink position and absence on unannotated pages. "
                  "This is not a physical-device, stylus, OCR, PDF annotation write-back or full "
                  "30-feature regression claim."),
    }
    (args.output / "verification.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({
        "status": report["status"],
        "android_sha256": artifacts["android"]["sha256"],
        "ios_sha256": artifacts["ios"]["sha256"],
        "pages": 3,
        "source_order": [2, 3, 4],
        "flat_image_only": True,
        "ink_positions": True,
        "output": str(args.output),
    }, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
