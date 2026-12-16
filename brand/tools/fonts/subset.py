"""Subsets the pinned upstream fonts of the brand registry (run by build-fonts.sh in a container).

Usage: python3 subset.py SOURCE_DIR OUT_DIR COVERAGE_FILE

Ranges: unicode-ranges.txt (Google Fonts' "latin" and "latin-ext" subsets, plus the arrows, marks
and operators the figures use). Layout features: the defaults plus tnum (tabular figures for
timings) and case; the mono drops its ligature features, so IDs, secrets and JSON never render as
ligatures. COVERAGE_FILE receives the code points each built file maps, which the dashboard's unit
tests compare with its interface copy (frontend/test/font-coverage.test.ts).
"""
import io
import sys
from pathlib import Path
from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

RANGES = Path(__file__).with_name("unicode-ranges.txt")


def unicodes():
    lines = [line.strip() for line in RANGES.read_text(encoding="utf-8").splitlines()]
    return subset.parse_unicodes(",".join(line for line in lines if line and not line.startswith("#")))


def build(source, out, limits, features_add, features_drop):
    font = TTFont(source)
    font = instancer.instantiateVariableFont(font, limits)
    # Reload the instanced font, so the subsetter reads fully parsed tables (the instancer leaves
    # lazily loaded gvar data that the subsetter cannot index).
    buffer = io.BytesIO()
    font.save(buffer)
    buffer.seek(0)
    font = TTFont(buffer)
    options = subset.Options()
    options.flavor = "woff2"
    options.layout_features = ["*"] if features_add == "*" else (
        [f for f in options.layout_features if f not in features_drop] + list(features_add))
    options.name_IDs = ["*"]  # keep the copyright, licence and version records (OFL requires the notices)
    options.name_languages = ["*"]
    options.notdef_outline = True
    options.hinting = False
    options.desubroutinize = True
    subsetter = subset.Subsetter(options)
    subsetter.populate(unicodes=unicodes())
    subsetter.subset(font)
    font.flavor = "woff2"
    font.save(out)
    return sorted(font.getBestCmap())


def ranges(points):
    spans, start, previous = [], None, None
    for point in points:
        if start is None:
            start = previous = point
        elif point == previous + 1:
            previous = point
        else:
            spans.append((start, previous))
            start = previous = point
    if start is not None:
        spans.append((start, previous))
    return ",".join(f"U+{a:04X}" if a == b else f"U+{a:04X}-{b:04X}" for a, b in spans)


src, dst, coverage = sys.argv[1], sys.argv[2], sys.argv[3]
sans = build(f"{src}/AtkinsonHyperlegibleNext-wght.ttf", f"{dst}/atkinson-hyperlegible-next-latin-wght.woff2",
             {"wght": (400, 800)}, ["tnum", "case", "zero"], [])
mono = build(f"{src}/jbm/fonts/variable/JetBrainsMono[wght].ttf", f"{dst}/jetbrains-mono-latin-wght.woff2",
             {"wght": (400, 600)}, [], ["liga", "calt", "clig", "dlig"])
with open(coverage, "w", encoding="utf-8") as handle:
    handle.write("# Code points mapped by each built subset (written by subset.py; do not edit).\n")
    handle.write(f"atkinson-hyperlegible-next-latin-wght.woff2 {ranges(sans)}\n")
    handle.write(f"jetbrains-mono-latin-wght.woff2 {ranges(mono)}\n")
