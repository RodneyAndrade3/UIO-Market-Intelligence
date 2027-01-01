package ec.uio.geography;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ec.uio.geography.application.GeographicSource;
import ec.uio.geography.application.GeographyStore;
import ec.uio.geography.application.GeographyUseCases;
import ec.uio.geography.domain.Geography.Access;
import ec.uio.geography.domain.Geography.Actor;
import ec.uio.geography.domain.Geography.Batch;
import ec.uio.geography.domain.Geography.Outcome;
import ec.uio.geography.domain.Geography.Point;
import ec.uio.geography.domain.Geography.Problem;
import ec.uio.geography.domain.Geography.Query;
import ec.uio.geography.domain.Geography.Rejection;
import ec.uio.geography.domain.Geography.Revision;
import ec.uio.geography.domain.Geography.Scope;
import ec.uio.geography.domain.Geography.Source;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class DiscoveryRadiusTest {
    @Test
    void appliesTheRequestMaximumWithinASeparateTestScope() {
        var owner = UUID.randomUUID();
        var revision = new Revision(1, 1, "synthetic:maximum-radius-test", 1);
        var center = new Point(-0.2202, -78.5123);
        var actor = new Actor(owner, "https://synthetic.invalid", UUID.randomUUID(),
                true, true, List.of("STUDY_OWNER"), UUID.randomUUID().toString());
        var access = new Access(actor, UUID.randomUUID(), revision);
        var scope = new Scope(access.studyId(), owner, "Draft", revision, center, 3000,
                "cafeteria", "Synthetic maximum radius test", true);
        var store = mock(GeographyStore.class);
        when(store.write(eq(owner), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        var source = mock(GeographicSource.class);
        when(source.description()).thenReturn(new Source("synthetic", "test", "1",
                "Synthetic", "Synthetic test", scope.coverage(), true));
        var maximum = new Query(center, 3000, scope.activityCode());
        when(source.query(maximum)).thenReturn(new Batch(List.of(), null, false));
        var geography = new GeographyUseCases((request, write) -> scope, store, source, (first, second) -> 0,
                ignored -> { throw new AssertionError("A pilot may never read a real source"); });

        assertThat(geography.discover(access, "maximum", maximum).value().outcome()).isEqualTo(Outcome.EMPTY);
        assertThatThrownBy(() -> geography.discover(access, "above-maximum", new Query(center, 3001, scope.activityCode())))
                .isInstanceOfSatisfying(Rejection.class, error -> {
                    assertThat(error.problem()).isEqualTo(Problem.INVALID);
                    assertThat(error).hasMessage("INVALID_SEARCH_AREA");
                });
    }
}
