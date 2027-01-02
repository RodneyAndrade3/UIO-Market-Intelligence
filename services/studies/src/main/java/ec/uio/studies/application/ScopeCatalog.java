package ec.uio.studies.application;

import ec.uio.studies.domain.StudyLocation;

public interface ScopeCatalog {
    record Scope(String reference, int version, String coverage, String status, boolean synthetic,
                 Double centerLatitude, Double centerLongitude, int maxRadiusM, String activityCode) {}
    Scope resolve(String reference, int version);

    default Scope resolve(String reference, int version, StudyLocation location) {
        if (location == null) return resolve(reference, version);
        if (!StudyLocation.REFERENCE.equals(reference) || version != 1) {
            throw new IllegalArgumentException("INVALID_STUDY_LOCATION");
        }
        return new Scope(reference, version, "Owner-selected Quito circle, radius " + location.radiusM() + " m",
                StudyLocation.STATUS, false, location.latitude(), location.longitude(), location.radiusM(), "cafeteria");
    }
}
