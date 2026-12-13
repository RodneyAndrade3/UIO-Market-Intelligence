package ec.uio.studies.application;

public interface NotificationResults {
    /** Returns true only when an identical result was already committed. */
    boolean record(NotificationResult result);
}
