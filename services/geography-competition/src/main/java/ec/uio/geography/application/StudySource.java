package ec.uio.geography.application;

import ec.uio.geography.domain.Geography.Place;
import ec.uio.geography.domain.Geography.Query;
import ec.uio.geography.domain.Geography.Source;
import java.util.List;

public interface StudySource {
    record Feature(Place place, String attribution) {}
    record Snapshot(Source source, List<Feature> features, int duplicates, int invalid,
                    String limitation, boolean failed) {}

    Snapshot query(Query query);
}
