package ec.uio.suppliers.application;

import ec.uio.suppliers.application.SupplierStore.Applied;
import ec.uio.suppliers.application.SupplierStore.Delivery;
import ec.uio.suppliers.application.SupplierStore.Receipt;
import ec.uio.suppliers.domain.Catalog;
import ec.uio.suppliers.domain.Catalog.Entry;
import ec.uio.suppliers.domain.Offer;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

public final class SupplierService {
    private final SupplierStore store;
    private final Clock clock;

    public SupplierService(SupplierStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public static final class Conflict extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Conflict(String reason) {
            super(reason);
        }
    }

    // Decode and validate only after receipt lookup. MS-04 may treat a validation
    // failure as final, so no such response may mask a previously committed command.
    public Receipt apply(UUID study, UUID commandId, String hash, Supplier<List<Offer>> decode,
                         Runnable reauthorize) {
        return store.write(study, () -> {
            var previous = store.delivery(study, commandId);
            if (previous.isPresent()) {
                Delivery saved = previous.orElseThrow();
                if (!saved.hash().equals(hash)) throw new Conflict("IDEMPOTENCY_CONFLICT");
                reauthorize.run();
                return saved.receipt();
            }
            List<Offer> offers = decode.get();
            if (offers.isEmpty() || offers.size() > Catalog.MAX_SUPPLIERS) {
                throw new IllegalArgumentException("SUPPLIER_LIMIT_EXCEEDED");
            }
            var businesses = new HashMap<Offer.Business, UUID>();
            var revisions = new HashMap<UUID, Entry>();
            for (Entry row : store.current(study)) {
                businesses.put(row.offer().business(), row.supplierId());
                revisions.put(row.offer().evidenceId(), row);
            }
            var seen = new HashSet<UUID>();
            var applied = new ArrayList<Applied>();
            LocalDate today = today();
            for (Offer offer : offers) {
                if (!seen.add(offer.evidenceId()) || offer.observedOn().isAfter(today)) {
                    throw new IllegalArgumentException("INVALID_EVIDENCE_REVISION");
                }
                var existing = revisions.get(offer.evidenceId());
                if (existing != null && (!existing.offer().sourceId().equals(offer.sourceId())
                        || existing.offer().sourceVersion() != offer.sourceVersion()
                        || !existing.offer().observedOn().equals(offer.observedOn()))) {
                    throw new IllegalArgumentException("INVALID_EVIDENCE_REVISION");
                }
                var supplier = businesses.computeIfAbsent(offer.business(), ignored -> UUID.randomUUID());
                if (existing != null && existing.offer().evidenceVersion() >= offer.evidenceVersion()) {
                    if (!existing.offer().equals(offer)) throw new Conflict("EVIDENCE_REVISION_CONFLICT");
                } else {
                    Entry row = new Entry(supplier, offer);
                    store.append(study, row);
                    revisions.put(offer.evidenceId(), row);
                }
                applied.add(new Applied(offer.evidenceId(), offer.evidenceVersion(), supplier));
            }
            if (revisions.values().stream().map(Entry::supplierId).distinct().count() > Catalog.MAX_SUPPLIERS) {
                throw new IllegalArgumentException("SUPPLIER_LIMIT_EXCEEDED");
            }
            Receipt receipt = new Receipt(UUID.randomUUID(), commandId, study, clock.instant(), List.copyOf(applied));
            store.save(new Delivery(hash, receipt));
            reauthorize.run();
            return receipt;
        });
    }

    public Catalog.Page list(UUID study, String input, int limit, int offset,
                             Function<List<UUID>, Set<UUID>> visible) {
        var rows = store.current(study);
        var ids = rows.stream().map(row -> row.offer().sourceId()).distinct().toList();
        var allowed = visible.apply(ids);
        var filtered = rows.stream().filter(row -> allowed.contains(row.offer().sourceId())).toList();
        return Catalog.list(filtered, input, limit, offset, today());
    }

    public List<Offer> history(UUID study, UUID supplier, Function<List<UUID>, Set<UUID>> visible) {
        var rows = store.history(study, supplier);
        var allowed = visible.apply(rows.stream().map(Offer::sourceId).distinct().toList());
        return rows.stream().filter(offer -> allowed.contains(offer.sourceId())).toList();
    }

    public LocalDate today() {
        return LocalDate.now(clock);
    }
}
