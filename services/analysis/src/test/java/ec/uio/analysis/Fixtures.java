package ec.uio.analysis;

import ec.uio.analysis.domain.StudyCut;
import ec.uio.analysis.domain.StudyCut.Context;
import ec.uio.analysis.domain.StudyCut.Coverage;
import ec.uio.analysis.domain.StudyCut.Key;
import ec.uio.analysis.domain.StudyCut.Observation;
import ec.uio.analysis.domain.StudyCut.Price;
import ec.uio.analysis.domain.StudyCut.Reference;
import ec.uio.analysis.domain.StudyCut.Topic;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class Fixtures {
    private Fixtures() {}

    public static final UUID STUDY = new UUID(0, 1);
    public static final Key KEY = new Key(STUDY, 1, 2);
    public static final Context CAFE = new Context("Compare coffee prices", Topic.PRICES, "cafeteria",
            "Synthetic Quito pilot, 500 m", Coverage.SYNTHETIC);

    public static StudyCut cut(Observation... observations) {
        return new StudyCut(KEY, CAFE, List.of(observations));
    }

    public static Observation observation(int id, Topic topic, boolean accepted, boolean conflicting, Price price) {
        return new Observation(STUDY, new Reference(new UUID(1, id), 1), new Reference(new UUID(2, id), 2),
                LocalDate.of(2026, 1, 1), "Synthetic, owner display only", topic, accepted, conflicting, price,
                topic == Topic.CUSTOMERS ? "Convenience sample, 3 respondents" : null);
    }

    public static Observation price(int id, int establishment, String group, BigDecimal amount) {
        return observation(id, Topic.PRICES, true, false, new Price(new UUID(3, establishment), group,
                amount, amount == null ? "Not listed" : null));
    }
}
