package ec.uio.geography.application;

import ec.uio.geography.domain.Geography.Discovery;
import ec.uio.geography.domain.Geography.Establishment;
import ec.uio.geography.domain.Geography.Published;
import ec.uio.geography.domain.Geography.Scope;
import ec.uio.geography.domain.Geography.Query;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public interface GeographyStore {
    <T> T write(UUID owner, Supplier<T> action);
    <T> Optional<T> replay(UUID owner, UUID study, String operation, String key, Object request, Class<T> type);
    void remember(UUID owner, UUID study, String operation, String key, Object request, Object result);
    int countDiscoveries(UUID owner, UUID study, Instant since);
    void saveDiscovery(UUID owner, Discovery discovery);
    Optional<Discovery> discovery(UUID study, UUID id);
    java.util.List<Establishment> latest(UUID study, String category);
    Optional<Establishment> establishment(UUID study, UUID id);
    List<UUID> activeEstablishments(Scope scope, List<UUID> ids);
    record Located(Establishment place, double distanceM, boolean imported) {}
    List<Located> nearby(UUID study, Query query, List<Establishment> candidates);
    void insertCandidate(Establishment value);
    void appendEstablishment(Establishment value);
    boolean savePublicationItem(UUID study, UUID establishment, Published item);
}
