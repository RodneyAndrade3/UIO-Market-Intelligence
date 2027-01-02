package ec.uio.studies.domain;

/** Owner-selected WGS84 center within the Quito search envelope, not a cadastral boundary. */
public record StudyLocation(double latitude, double longitude, int radiusM) {
    public static final String REFERENCE = "owner:quito";
    public static final String STATUS = "OWNER_SELECTED";

    public StudyLocation {
        if (!Double.isFinite(latitude) || latitude < -0.5 || latitude > 0.1
                || !Double.isFinite(longitude) || longitude < -78.7 || longitude > -78.3
                || radiusM < 100 || radiusM > 3000) {
            throw new IllegalArgumentException("INVALID_STUDY_LOCATION");
        }
    }
}
