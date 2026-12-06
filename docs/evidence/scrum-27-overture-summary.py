"""Summarize the public Overture sample described in the SCRUM-27 note."""

import argparse
import hashlib
import json
from collections import Counter
from pathlib import Path

from geographiclib.geodesic import Geodesic


CENTER_LATITUDE = -0.2009
CENTER_LONGITUDE = -78.4916
RADIUS_METERS = 600
COMPETITORS = {"cafe", "coffee_shop", "cafeteria"}
CONTEXT = {"college", "university", "corporate_office", "office", "shopping_mall"}


def summarize(raw):
    counts = Counter()
    categories = Counter()
    identifiers = set()
    features = json.loads(raw)["features"]
    for feature in features:
        counts["bboxFeatures"] += 1
        geometry = feature.get("geometry") or {}
        if geometry.get("type") != "Point":
            counts["withoutPoint"] += 1
            continue
        longitude, latitude = geometry["coordinates"][:2]
        distance = Geodesic.WGS84.Inverse(
            CENTER_LATITUDE, CENTER_LONGITUDE, latitude, longitude
        )["s12"]
        if distance > RADIUS_METERS:
            counts["outsideCircle"] += 1
            continue

        properties = feature["properties"]
        identifier = properties.get("id") or feature.get("id")
        if identifier is None:
            counts["withoutIdentifier"] += 1
            continue
        if identifier in identifiers:
            counts["duplicateIdentifiers"] += 1
            continue
        identifiers.add(identifier)
        counts["uniqueWithPointInCircle"] += 1

        primary = (properties.get("taxonomy") or {}).get("primary")
        category = primary or properties.get("basic_category")
        if category in COMPETITORS:
            counts["competitorCandidates"] += 1
            categories[category] += 1
        elif category in CONTEXT:
            counts["contextCandidates"] += 1
            categories[category] += 1

    return {
        "downloadSha256": hashlib.sha256(raw).hexdigest(),
        "center": {"latitude": CENTER_LATITUDE, "longitude": CENTER_LONGITUDE},
        "radiusM": RADIUS_METERS,
        "counts": {
            name: counts[name]
            for name in (
                "bboxFeatures", "outsideCircle", "withoutPoint", "withoutIdentifier",
                "duplicateIdentifiers", "uniqueWithPointInCircle",
                "competitorCandidates", "contextCandidates",
            )
        },
        "matchedCategories": dict(sorted(categories.items())),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("geojson", type=Path)
    raw = parser.parse_args().geojson.read_bytes()
    print(json.dumps(summarize(raw), indent=2))


if __name__ == "__main__":
    main()
