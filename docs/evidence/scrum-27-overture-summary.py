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
CONTEXT = {"college_university", "corporate_or_business_office", "shopping_mall"}


def is_valid_position(position):
    # Closed numeric ranges also reject NaN and infinities.
    return (
        isinstance(position, list)
        and len(position) == 2
        and all(type(value) in (int, float) for value in position)
        and -180 <= position[0] <= 180
        and -90 <= position[1] <= 90
    )


def summarize(raw):
    counts = Counter()
    categories = Counter()
    provenance = Counter()
    candidate_provenance = Counter()
    identifiers = set()
    features = json.loads(raw)["features"]
    for feature in features:
        counts["bboxFeatures"] += 1
        geometry = feature.get("geometry")
        if not isinstance(geometry, dict) or geometry.get("type") != "Point":
            counts["withoutPoint"] += 1
            continue
        position = geometry.get("coordinates")
        if not is_valid_position(position):
            counts["invalidCoordinates"] += 1
            continue
        longitude, latitude = position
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
        sources = {
            (source["dataset"], source.get("license") or "")
            for source in properties.get("sources") or []
            if source.get("dataset")
        }
        provenance.update(sources)

        if category in COMPETITORS:
            counts["competitorCandidates"] += 1
        elif category in CONTEXT:
            counts["contextCandidates"] += 1
        else:
            continue

        categories[category] += 1
        candidate_provenance.update(sources)

    return {
        "downloadSha256": hashlib.sha256(raw).hexdigest(),
        "center": {"latitude": CENTER_LATITUDE, "longitude": CENTER_LONGITUDE},
        "radiusM": RADIUS_METERS,
        "counts": {
            name: counts[name]
            for name in (
                "bboxFeatures", "outsideCircle", "withoutPoint", "invalidCoordinates",
                "withoutIdentifier", "duplicateIdentifiers", "uniqueWithPointInCircle",
                "competitorCandidates", "contextCandidates",
            )
        },
        "matchedCategories": dict(sorted(categories.items())),
        "sourceProvenance": [
            {
                "dataset": dataset,
                "license": license_name or None,
                "featuresInCircle": provenance[dataset, license_name],
                "candidatesInCircle": candidate_provenance[dataset, license_name],
            }
            for dataset, license_name in sorted(provenance)
        ],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("geojson", type=Path)
    raw = parser.parse_args().geojson.read_bytes()
    print(json.dumps(summarize(raw), indent=2))


if __name__ == "__main__":
    main()
