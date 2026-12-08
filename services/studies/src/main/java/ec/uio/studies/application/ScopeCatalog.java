package ec.uio.studies.application;

public interface ScopeCatalog {
    record Scope(String reference, int version, String coverage, String status, boolean synthetic,
                 Double centerLatitude, Double centerLongitude, int maxRadiusM, String activityCode) {}
    Scope resolve(String reference, int version);
}
