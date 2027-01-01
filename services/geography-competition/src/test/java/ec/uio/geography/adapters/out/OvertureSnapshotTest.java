package ec.uio.geography.adapters.out;

import static org.assertj.core.api.Assertions.assertThat;

import ec.uio.geography.domain.Geography.Point;
import ec.uio.geography.domain.Geography.Query;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class OvertureSnapshotTest {
    private static final Query QUERY = new Query(new Point(-0.184, -78.485), 500, "cafeteria");
    private static final String FEATURE = """
            {"type":"Feature","id":"one","geometry":{"type":"Point","coordinates":[-78.485,-0.184]},
             "properties":{"names":{"primary":"Test"},"basic_category":"coffee_shop",
             "sources":[{"dataset":"test","license":"test-only"}]}}
            """;

    private static final String COLLECTION = """
            {"type":"FeatureCollection","release":"2026-11-18.0",
             "bbox":[-78.6,-0.3,-78.4,0.0],"features":[%s]}
            """;

    private ec.uio.geography.application.StudySource.Snapshot snapshot(String data) throws IOException {
        var file = Files.writeString(directory.resolve("places.json"), data);
        return new OvertureSnapshot(file.toString(), new ObjectMapper()).query(QUERY);
    }

    @Test
    void rejectsInconsistentHeadersAndImpossibleExtents() throws IOException {
        var empty = COLLECTION.formatted("");
        for (var invalid : java.util.List.of(empty.replace("FeatureCollection", "Feature"),
                empty.replace("2026-11-18.0", "unversioned"), empty.replace("[]", "{}"),
                empty.replace("[-78.6,-0.3,-78.4,0.0]", "null"),
                empty.replace(",0.0]", "]"), empty.replace("-78.4", "null"),
                empty.replace("-78.6", "-181"), empty.replace("-78.4", "181"),
                empty.replace("-78.4", "-78.6"), empty.replace("-0.3", "-91"),
                empty.replace("0.0]", "91]"), empty.replace("0.0]", "-0.3]"))) {
            var response = snapshot(invalid);
            assertThat(response.failed()).isTrue();
            assertThat(response.features()).isEmpty();
            assertThat(response.limitation()).isEqualTo("SNAPSHOT_UNAVAILABLE");
        }
        var available = snapshot(empty);
        assertThat(available.failed()).isFalse();
        assertThat(available.limitation()).isNull();
        assertThat(available.source().synthetic()).isFalse();
    }

    @Test
    void excludesInvalidFeaturesAndClosedBusinessesBeforeAttribution() throws IOException {
        var invalid = java.util.List.of(
                FEATURE.replace("Feature", "Record"), FEATURE.replace("one", "bad id"),
                FEATURE.replace("Test", " "), FEATURE.replace("Test", "x".repeat(201)),
                FEATURE.replace("Test", "x".repeat(257)), FEATURE.replace("Test", "bad" + "\\u0000" + "name"),
                FEATURE.replace("Point", "Polygon"), FEATURE.replace("[-78.485,-0.184]", "null"),
                FEATURE.replace("[-78.485,-0.184]", "[1]"), FEATURE.replace("-78.485", "null"),
                FEATURE.replace("-0.184", "false"), FEATURE.replace("-78.485", "-181"),
                FEATURE.replace("-0.184", "91"), FEATURE.replace("-78.485", "-78.7"),
                FEATURE.replace("-78.485", "-78.3"), FEATURE.replace("-0.184", "-0.4"),
                FEATURE.replace("-0.184", "0.1"), FEATURE.replace("test-only", ""),
                FEATURE.replace("dataset", "unrecognized"), FEATURE.replace("sources", "no_sources"));
        var closed = FEATURE.replace("\"properties\":{", "\"properties\":{\"operating_status\":\"permanently_closed\",");
        var data = String.join(",", invalid) + "," + closed + "," + FEATURE.replace("coffee_shop", "unknown");
        var result = snapshot(COLLECTION.formatted(data));
        assertThat(result.invalid()).isEqualTo(invalid.size());
        assertThat(result.features()).isEmpty();
        assertThat(result.source().attribution()).doesNotContain("test-only");
        assertThat(result.limitation()).isEqualTo("INVALID_SOURCE_RECORDS");
    }

    @Test
    void mapsPrimaryCategoriesAndFiltersBothAxesWithinTheSearchEnvelope() throws IOException {
        var records = new java.util.ArrayList<String>();
        for (String type : java.util.List.of("university", "office", "shopping_mall", "school", "cafe")) {
            records.add(FEATURE.replace("\"properties\":{", "\"properties\":{\"id\":\"" + type
                    + "\",\"taxonomy\":{\"primary\":\"" + type + "\"},"));
        }
        records.add(FEATURE.replace("one", "east").replace("-78.485", "-78.42"));
        records.add(FEATURE.replace("one", "north").replace("-0.184", "-0.04"));
        var result = snapshot(COLLECTION.formatted(String.join(",", records)));
        assertThat(result.features()).extracting(f -> f.place().category())
                .containsExactly("university", "office", "shopping_mall", "school", "cafeteria");
        assertThat(result.invalid()).isZero();
        assertThat(result.duplicates()).isZero();
        assertThat(result.limitation()).isNull();
    }

    @TempDir
    Path directory;

    @Test
    void separatesDisabledFromUnreadableOrMalformed() throws IOException {
        var mapper = new ObjectMapper();
        var file = directory.resolve("snapshot");
        assertThat(new OvertureSnapshot("", mapper).query(QUERY).source().provider()).isEqualTo("study");
        assertThat(new OvertureSnapshot(file.toString(), mapper).query(QUERY).failed()).isTrue();
        Files.writeString(file, "{");
        assertThat(new OvertureSnapshot(file.toString(), mapper).query(QUERY).limitation())
                .isEqualTo("SNAPSHOT_UNAVAILABLE");
    }

    @Test
    void checksProvenanceDuplicatesTaxonomyAndEdgeCoverage() throws IOException {
        var file = directory.resolve("places");
        Files.writeString(file, """
                {"type":"FeatureCollection","release":"2026-11-18.0","synthetic":true,
                 "bbox":[-78.49,-0.19,-78.48,-0.17],"features":[%s]}
                """.formatted(String.join(",", FEATURE, FEATURE,
                FEATURE.replace("one", "two").replace("coffee_shop", "high_school"),
                FEATURE.replace("test-only", ""), FEATURE.replace("-78.485", "-181"))));
        var reader = new OvertureSnapshot(file.toString(), new ObjectMapper());
        var result = reader.query(QUERY);
        assertThat(result.invalid()).isEqualTo(2);
        assertThat(result.duplicates()).isEqualTo(1);
        assertThat(result.source().synthetic()).isTrue();
        assertThat(result.source().attribution()).contains("test-only");
        assertThat(result.features()).extracting(f -> f.place().category()).containsExactly("cafeteria", "school");
        assertThat(reader.query(new Query(QUERY.center(), 750, "cafeteria")).limitation()).isEqualTo("SNAPSHOT_BOUNDS");
    }
}
