"""Subsets the pinned upstream fonts for the marketing site (run by build-fonts.sh in a container).

Usage: python3 subset.py SOURCE_DIR OUT_DIR

Ranges: Google Fonts' "latin" and "latin-ext" subsets, plus the arrows and box-drawing points the
figures use. Layout features: the defaults plus tnum (tabular figures for timings) and case; the mono
drops its ligature features because the site sets font-variant-ligatures: none.
"""
import io
import sys
from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

LATIN = ("U+0000-00FF,U+0131,U+0152-0153,U+02BB-02BC,U+02C6,U+02DA,U+02DC,U+0304,U+0308,U+0329,"
         "U+2000-206F,U+20AC,U+2122,U+2191,U+2193,U+2212,U+2215,U+FEFF,U+FFFD")
LATIN_EXT = ("U+0100-02BA,U+02BD-02C5,U+02C7-02CC,U+02CE-02D7,U+02DD-02FF,U+1D00-1DBF,U+1E00-1E9F,"
             "U+1EF2-1EFF,U+2020,U+20A0-20AB,U+20AD-20C0,U+2113,U+2C60-2C7F,U+A720-A7FF")
EXTRA = "U+2190-2199,U+2713,U+2715,U+00B1,U+00D7"


def unicodes():
    return subset.parse_unicodes(",".join([LATIN, LATIN_EXT, EXTRA]))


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


src, dst = sys.argv[1], sys.argv[2]
build(f"{src}/AtkinsonHyperlegibleNext-wght.ttf", f"{dst}/atkinson-hyperlegible-next-latin-wght.woff2",
      {"wght": (400, 800)}, ["tnum", "case", "zero"], [])
build(f"{src}/jbm/fonts/variable/JetBrainsMono[wght].ttf", f"{dst}/jetbrains-mono-latin-wght.woff2",
      {"wght": (400, 600)}, [], ["liga", "calt", "clig", "dlig"])
