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
