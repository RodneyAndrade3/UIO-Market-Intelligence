package ec.uio.geography.application;

import ec.uio.geography.domain.Geography.Batch;
import ec.uio.geography.domain.Geography.Query;
import ec.uio.geography.domain.Geography.Source;

public interface GeographicSource {
    Source description();
    Batch query(Query query);
}
