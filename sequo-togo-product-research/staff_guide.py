"""Render the Product Library research guide as a standalone HTML file."""

import json
from pathlib import Path


_TEMPLATE = Path(__file__).with_suffix(".html")
_PAYLOAD_MARKER = "/* SEQUO_GUIDE_PAYLOAD */"


def render_guide(products, brands, sources, reviews, manifest) -> str:
    """Return UTF-8-ready HTML without making network or filesystem writes."""
    library = manifest.get("libraryExport")
    if isinstance(library, dict):
        library = library.get("state") or library.get("status")

    payload = json.dumps(
        {
            "products": products,
            "brands": brands,
            "sources": sources,
            "reviews": reviews,
            "counts": manifest.get("counts", {}),
            "libraryState": library if isinstance(library, str) else None,
        },
        ensure_ascii=False,
        separators=(",", ":"),
        allow_nan=False,
    )
    # HTML parses script closing tags before JSON.parse sees the text.
    payload = (
        payload.replace("&", "\\u0026")
        .replace("<", "\\u003c")
        .replace(">", "\\u003e")
    )
    return _TEMPLATE.read_text(encoding="utf-8").replace(_PAYLOAD_MARKER, payload, 1)
