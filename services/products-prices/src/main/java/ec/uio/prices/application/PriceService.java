package ec.uio.prices.application;

import ec.uio.prices.application.PriceStore.Item;
import ec.uio.prices.application.PriceStore.Receipt;
import ec.uio.prices.domain.Price;
import ec.uio.prices.domain.Revision;
import ec.uio.prices.domain.Unit;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

public final class PriceService {
    public static final int LIMIT = 1000;
    private final PriceStore store;
    private final Clock clock;

    public PriceService(PriceStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public Receipt apply(UUID study, UUID command, String digest, List<Price> items,
                         Function<Set<UUID>, Set<UUID>> active, Runnable reauthorize) {
        return store.write(study, () -> {
            var replay = store.replay(study, command, digest);
            if (replay.isPresent()) {
                reauthorize.run();
                return replay.orElseThrow();
            }
            if (items.isEmpty() || items.size() > LIMIT) throw new IllegalArgumentException("PRICE_LIMIT");
            var current = new HashMap<UUID, Revision>();
            store.current(study).forEach(row -> current.put(row.price().evidenceId(), row));
            var evidence = new HashSet<UUID>();
            var establishments = new HashSet<UUID>();
            var applied = new ArrayList<Item>();
            var revisions = new ArrayList<Revision>();
            var today = today();
            for (var item : items) {
                if (item.observedOn().isAfter(today)) throw new IllegalArgumentException("INVALID_PRICE_FIELDS");
                if (!evidence.add(item.evidenceId())) throw new IllegalArgumentException("INVALID_EVIDENCE_REVISION");
                establishments.add(item.establishmentId());
                var previous = current.get(item.evidenceId());
                Revision row = revise(study, command, item, previous);
                if (row != previous) {
                    current.put(item.evidenceId(), row);
                    revisions.add(row);
                }
                applied.add(new Item(item.evidenceId(), item.evidenceVersion(), row.priceId()));
            }
            if (current.size() > LIMIT) throw new IllegalArgumentException("PRICE_LIMIT");
            var dimensions = new HashMap<UUID, Unit>();
            for (var row : current.values()) {
                var unit = Unit.parse(row.price().unit()).base();
                var existing = dimensions.putIfAbsent(row.productId(), unit);
                if (existing != null && unit != existing) throw new IllegalArgumentException("INCOMPATIBLE_UNIT");
            }
            if (!active.apply(establishments).containsAll(establishments)) {
                throw new IllegalArgumentException("INACTIVE_ESTABLISHMENT");
            }
            var receipt = new Receipt(command, study, UUID.randomUUID(), clock.instant(), List.copyOf(applied));
            store.append(receipt, digest, revisions);
            reauthorize.run();
            return receipt;
        });
    }

    private static Revision revise(UUID study, UUID command, Price price, Revision previous) {
        if (previous == null) return new Revision(UUID.randomUUID(), price.productId(study), 1, command, price);
        var old = previous.price();
        // A corrected CSV batch can contain unchanged rows.
        if (old.equals(price)) return previous;
        if (price.evidenceVersion() <= old.evidenceVersion() || !price.sourceId().equals(old.sourceId())
                || price.sourceVersion() != old.sourceVersion() || !price.observedOn().equals(old.observedOn())) {
            throw new IllegalArgumentException("INVALID_EVIDENCE_REVISION");
        }
        return new Revision(previous.priceId(), price.productId(study), previous.revision() + 1, command, price);
    }

    public List<Revision> current(UUID study) {
        return store.current(study);
    }

    public LocalDate today() {
        return LocalDate.now(clock);
    }
}
