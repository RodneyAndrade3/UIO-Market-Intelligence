package ec.uio.studies.application;

/** Return only after broker confirmation and, for addressed work, routing validation. */
@FunctionalInterface
public interface ConfirmedPublisher {
    void publish(DeliveryStore.Work work) throws Exception;
}
