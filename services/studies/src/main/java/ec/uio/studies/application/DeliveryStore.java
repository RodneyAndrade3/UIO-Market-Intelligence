package ec.uio.studies.application;

import java.util.Optional;
import java.util.UUID;

/** Durable claims are committed before broker I/O; tokens fence expired owners. */
public interface DeliveryStore {
    enum Stage { FACT, INBOX, COMMAND }
    record Work(UUID id, UUID token, int attempt, String body) {}
    UUID receive(String topic, int partition, long offset, String key, String body);
    boolean settled(UUID inboxId);
    Optional<Work> claim(Stage stage);
    void project(Work inbox);
    void complete(Stage stage, Work work);
    void fail(Stage stage, Work work, String reason);
}
