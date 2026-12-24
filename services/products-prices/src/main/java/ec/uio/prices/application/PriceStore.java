package ec.uio.prices.application;

import ec.uio.prices.domain.Revision;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public interface PriceStore {
    record Item(UUID evidenceId, long evidenceVersion, UUID priceId) { }
    record Receipt(UUID commandId, UUID studyId, UUID receiptId, Instant committedAt, List<Item> prices) { }

    <T> T write(UUID study, Supplier<T> action);
    Optional<Receipt> replay(UUID study, UUID command, String digest);
    List<Revision> current(UUID study);
    void append(Receipt receipt, String digest, List<Revision> revisions);

    final class Conflict extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public Conflict() {
            super("PRICE_COMMAND_CONFLICT");
        }
    }
}
