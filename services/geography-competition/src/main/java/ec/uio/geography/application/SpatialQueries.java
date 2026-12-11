package ec.uio.geography.application;

import ec.uio.geography.domain.Geography.Point;

public interface SpatialQueries {
    double distance(Point first, Point second);
}
