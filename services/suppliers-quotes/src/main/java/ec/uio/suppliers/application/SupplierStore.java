package ec.uio.suppliers.application;

import ec.uio.suppliers.domain.Catalog.Entry;
import ec.uio.suppliers.domain.Offer;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public interface SupplierStore {
    record Applied(UUID evidenceId, long evidenceVersion, UUID supplierId) { }
    record Receipt(UUID receiptId, UUID commandId, UUID studyId, Instant committedAt, List<Applied> suppliers) { }
    record Delivery(String hash, Receipt receipt) { }

    <T> T write(UUID study, Supplier<T> work);
    Optional<Delivery> delivery(UUID study, UUID commandId);
    void save(Delivery delivery);
    void append(UUID study, Entry entry);
    List<Entry> current(UUID study);
    List<Offer> history(UUID study, UUID supplierId);
}
