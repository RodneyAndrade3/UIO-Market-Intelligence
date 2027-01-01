package ec.uio.geography.adapters.out;

import ec.uio.geography.application.StudySource;
import ec.uio.geography.domain.Geography.Place;
import ec.uio.geography.domain.Geography.Point;
import ec.uio.geography.domain.Geography.Query;
import ec.uio.geography.domain.Geography.Source;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** One bounded, immutable extract per process. No owner location or identity leaves MS-03. */
@Component
final class OvertureSnapshot implements StudySource {
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Source LOCAL = new Source("study", "study-establishments", "1", "Per-record terms",
            "Manual entries and published evidence", "Study records only, not a market census.", false);
    private final Snapshot snapshot;
    private final Bounds bounds;

    OvertureSnapshot(@Value("${uio.source.overture-file:}") String file, ObjectMapper mapper) {
        Snapshot result = new Snapshot(LOCAL, List.of(), 0, 0, null, false);
        Bounds extent = null;
        if (!file.isBlank()) {
            try (var input = Files.newInputStream(Path.of(file))) {
                byte[] bytes = input.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) throw new IOException("Snapshot too large");
                JsonNode root = mapper.readTree(bytes);
                extent = Bounds.parse(root.path("bbox"));
                result = load(root, extent);
            } catch (IOException | IllegalArgumentException | JacksonException error) {
                result = new Snapshot(LOCAL, List.of(), 0, 0, "SNAPSHOT_UNAVAILABLE", true);
            }
        }
        snapshot = result;
        bounds = extent;
    }

    @Override
    public Snapshot query(Query query) {
        if (bounds == null || snapshot.failed()) return snapshot;
        // Conservative envelope for Quito only. PostGIS performs the final spheroidal check.
        double delta = query.radiusM() / 110000.0;
        Point center = query.center();
        var nearby = snapshot.features().stream().filter(item -> {
            Point point = item.place().position();
            return Math.abs(point.latitude() - center.latitude()) <= delta
                    && Math.abs(point.longitude() - center.longitude()) <= delta;
        }).toList();
        String limitation = bounds.contains(center, delta) ? snapshot.limitation() : "SNAPSHOT_BOUNDS";
        return new Snapshot(snapshot.source(), nearby, snapshot.duplicates(), snapshot.invalid(), limitation, false);
    }

    private static Snapshot load(JsonNode root, Bounds extent) throws IOException {
        String release = root.path("release").asString("");
        if (!"FeatureCollection".equals(root.path("type").asString("")) || !root.path("features").isArray()
                || !release.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}[.][0-9]+")) {
            throw new IOException("Invalid snapshot header");
        }
        boolean fixture = root.path("synthetic").asBoolean(false);
        String label = (fixture ? "Fixture · " : "") + "Overture Maps Places " + release;
        var places = new ArrayList<Feature>();
        var seen = new HashSet<String>();
        var credits = new TreeSet<String>();
        var licenses = new TreeSet<String>();
        int invalid = 0;
        int duplicates = 0;
        for (var item : root.path("features")) {
            JsonNode props = item.path("properties");
            String category = category(props);
            if (category == null || "permanently_closed".equals(props.path("operating_status").asString(""))) continue;
            String id = text(props, "id");
            if (id.isEmpty()) id = text(item, "id");
            String name = text(props.path("names"), "primary");
            Point point = position(item.path("geometry"));
            var sources = new TreeSet<String>();
            var terms = new TreeSet<String>();
            if (props.path("sources").isArray()) {
                for (var source : props.path("sources")) {
                    String dataset = text(source, "dataset");
                    String license = text(source, "license");
                    if (dataset.isBlank() || license.isBlank()) {
                        sources.clear();
                        break;
                    }
                    sources.add(dataset + " (" + license + ")");
                    terms.add(license);
                }
            }
            if (!"Feature".equals(text(item, "type")) || !IDENTIFIER.matcher(id).matches()
                    || name.isBlank() || name.length() > 200 || point == null
                    || !extent.contains(point, 0) || sources.isEmpty()) {
                invalid++;
                continue;
            }
            if (!seen.add(id)) {
                duplicates++;
                continue;
            }
            credits.addAll(sources);
            licenses.addAll(terms);
            var place = new Place(id, name, category, point);
            places.add(new Feature(place, label + " · " + String.join(", ", sources)));
        }
        String attribution = label + (credits.isEmpty() ? "" : " · " + String.join(", ", credits));
        var provider = new Source("overture", "places", release, String.join(", ", licenses), attribution,
                "Extracto local y registros del estudio. Cobertura sin verificar.", fixture);
        return new Snapshot(provider, List.copyOf(places), duplicates, invalid,
                invalid > 0 ? "INVALID_SOURCE_RECORDS" : null, false);
    }

    private static String text(JsonNode node, String key) {
        var value = node.path(key);
        if (!value.isString()) return "";
        String text = value.asString().strip();
        return text.length() > 256 || text.indexOf(0) >= 0 ? "" : text;
    }

    private static String category(JsonNode props) {
        String type = text(props.path("taxonomy"), "primary");
        if (type.isEmpty()) type = text(props, "basic_category");
        return switch (type) {
            case "cafe", "coffee_shop", "cafeteria" -> "cafeteria";
            case "college_university", "university", "college" -> "university";
            case "school", "elementary_school", "middle_school", "high_school", "primary_school",
                 "secondary_school", "private_school", "public_school", "preschool" -> "school";
            case "corporate_or_business_office", "office" -> "office";
            case "shopping_mall" -> "shopping_mall";
            default -> null;
        };
    }

    private static Point position(JsonNode geometry) {
        var pair = geometry.path("coordinates");
        if (!"Point".equals(text(geometry, "type")) || !pair.isArray() || pair.size() != 2
                || !pair.get(0).isNumber() || !pair.get(1).isNumber()) return null;
        double x = pair.get(0).asDouble();
        double y = pair.get(1).asDouble();
        return Math.abs(x) <= 180 && Math.abs(y) <= 90 ? new Point(y, x) : null;
    }

    private record Bounds(double west, double south, double east, double north) {
        static Bounds parse(JsonNode bbox) throws IOException {
            if (!bbox.isArray() || bbox.size() != 4) throw new IOException("Invalid bbox");
            for (var value : bbox) if (!value.isNumber()) throw new IOException("Invalid bbox coordinate");
            double w = bbox.get(0).asDouble();
            double s = bbox.get(1).asDouble();
            double e = bbox.get(2).asDouble();
            double n = bbox.get(3).asDouble();
            if (!(w >= -180 && e <= 180 && w < e && s >= -90 && n <= 90 && s < n)) {
                throw new IOException("Invalid bbox bounds");
            }
            return new Bounds(w, s, e, n);
        }

        boolean contains(Point point, double margin) {
            return point.longitude() - margin >= west && point.longitude() + margin <= east
                    && point.latitude() - margin >= south && point.latitude() + margin <= north;
        }
    }
}
