package ec.uio.studies.application;

/** One bounded attempt; scheduling and transport are adapters. */
public final class RelayDelivery {
    private final DeliveryStore store;
    public RelayDelivery(DeliveryStore store) { this.store = store; }

    public boolean run(DeliveryStore.Stage stage, ConfirmedPublisher publisher) {
        var claim = store.claim(stage);
        if (claim.isEmpty()) return false;
        var work = claim.orElseThrow();
        try {
            if (stage == DeliveryStore.Stage.INBOX) store.project(work);
            else {
                publisher.publish(work);
                store.complete(stage, work);
            }
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            // Do not persist payloads, credentials, provider errors or exception messages.
            Throwable cause = error;
            for (int depth = 0; depth < 8 && cause.getCause() != null; depth++) cause = cause.getCause();
            store.fail(stage, work, cause.getClass().getSimpleName());
        }
        return true;
    }
}
