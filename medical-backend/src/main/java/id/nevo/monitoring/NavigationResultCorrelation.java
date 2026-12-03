package id.nevo.monitoring;

import java.util.Set;
import java.util.UUID;

/** Offline contract only; no gateway listener, mission mutation, or physical arrival assertion. */
public final class NavigationResultCorrelation {
    private NavigationResultCorrelation() { }

    public record Expected(UUID missionId, UUID manifestId, int sequence, String robotId,
                           UUID goalId, long lastSequence, Set<UUID> observedEvents) { }
    public record Event(UUID eventId, UUID missionId, UUID manifestId, int sequence,
                        String robotId, UUID goalId, long eventSequence, String nav2Result) { }

    public static String evaluate(Expected expected, Event event) {
        if (expected == null || event == null || event.eventId() == null || event.goalId() == null
                || event.missionId() == null || event.manifestId() == null || event.robotId() == null
                || !Set.of("SUCCEEDED", "ABORTED", "CANCELED").contains(event.nav2Result())) return "INVALID";
        if (expected.observedEvents() != null && expected.observedEvents().contains(event.eventId())) return "DUPLICATE";
        if (!expected.missionId().equals(event.missionId()) || !expected.manifestId().equals(event.manifestId())
                || expected.sequence() != event.sequence() || !expected.robotId().equals(event.robotId())
                || !expected.goalId().equals(event.goalId())) return "MISMATCH";
        if (event.eventSequence() <= expected.lastSequence()) return "OUT_OF_ORDER";
        return "OBSERVED_UNVERIFIED";
    }
}
