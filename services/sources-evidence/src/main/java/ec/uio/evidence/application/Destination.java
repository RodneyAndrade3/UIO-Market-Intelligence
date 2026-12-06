package ec.uio.evidence.application;

import ec.uio.evidence.domain.Records.Publication;
import ec.uio.evidence.domain.Records.Receipt;
import java.util.Optional;

@FunctionalInterface
public interface Destination {
    Optional<Receipt> apply(Publication publication, StudyAuthorization.Actor actor);
}
