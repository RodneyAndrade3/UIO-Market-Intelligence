package ec.uio.evidence.application;

import ec.uio.evidence.domain.Records.Publication;
import ec.uio.evidence.domain.Records.Receipt;

@FunctionalInterface
public interface Destination {
    Outcome apply(Publication publication, StudyAuthorization.Actor actor);

    sealed interface Outcome permits Pending, Applied, Rejected { }

    record Pending() implements Outcome { }

    record Applied(Receipt receipt) implements Outcome { }

    record Rejected(String code) implements Outcome { }
}
