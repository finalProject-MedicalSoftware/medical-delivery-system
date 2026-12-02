package id.nevo.monitoring;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NavigationResultCorrelationTest {
    @Test void verifiesIdentityOrderingAndDuplicateWithoutClaimingDelivery() {
        UUID mission = UUID.randomUUID(), manifest = UUID.randomUUID(), goal = UUID.randomUUID(), event = UUID.randomUUID();
        var expected = new NavigationResultCorrelation.Expected(mission, manifest, 2, "NEVO-01", goal, 4, Set.of());
        var success = new NavigationResultCorrelation.Event(event, mission, manifest, 2, "NEVO-01", goal, 5, "SUCCEEDED");
        assertEquals("OBSERVED_UNVERIFIED", NavigationResultCorrelation.evaluate(expected, success));
        assertEquals("MISMATCH", NavigationResultCorrelation.evaluate(expected,
                new NavigationResultCorrelation.Event(event, mission, manifest, 2, "OTHER", goal, 5, "SUCCEEDED")));
        assertEquals("MISMATCH", NavigationResultCorrelation.evaluate(expected,
                new NavigationResultCorrelation.Event(event, mission, manifest, 2, "NEVO-01", UUID.randomUUID(), 5, "SUCCEEDED")));
        assertEquals("OUT_OF_ORDER", NavigationResultCorrelation.evaluate(expected,
                new NavigationResultCorrelation.Event(event, mission, manifest, 2, "NEVO-01", goal, 4, "SUCCEEDED")));
        assertEquals("DUPLICATE", NavigationResultCorrelation.evaluate(
                new NavigationResultCorrelation.Expected(mission, manifest, 2, "NEVO-01", goal, 4, Set.of(event)), success));
        for (String result : Set.of("ABORTED", "CANCELED")) {
            assertEquals("OBSERVED_UNVERIFIED", NavigationResultCorrelation.evaluate(expected,
                    new NavigationResultCorrelation.Event(event, mission, manifest, 2, "NEVO-01", goal, 5, result)));
        }
    }
}
