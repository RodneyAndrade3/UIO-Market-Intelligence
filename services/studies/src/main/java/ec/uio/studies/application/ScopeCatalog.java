package ec.uio.studies.application;

public interface ScopeCatalog {
    record Scope(String reference, int version, String coverage, String status, boolean synthetic) {}
    Scope resolve(String reference, int version);
}
