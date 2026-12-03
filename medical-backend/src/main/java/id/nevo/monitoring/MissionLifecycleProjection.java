package id.nevo.monitoring;

import java.util.List;
import java.util.Map;

/** Read-only software projection. MOCK_CONFIRMED never means physical delivery. */
public final class MissionLifecycleProjection {
    private MissionLifecycleProjection() { }

    public static String handoff(String navigationStatus, boolean mockEvidence) {
        if ("FAILED".equals(navigationStatus) || "CANCELLED".equals(navigationStatus) ||
                "UNKNOWN".equals(navigationStatus)) return "RECONCILIATION_REQUIRED";
        if (mockEvidence) return "MOCK_CONFIRMED";
        return "PENDING";
    }

    public static String manifest(List<Map<String, Object>> stops) {
        if (stops == null || stops.isEmpty()) return "UNKNOWN";
        long confirmed = stops.stream().filter(s -> "MOCK_CONFIRMED".equals(s.get("handoffStatus"))).count();
        long unresolved = stops.stream().filter(s -> "RECONCILIATION_REQUIRED".equals(s.get("handoffStatus"))).count();
        if (confirmed == stops.size()) return "COMPLETED_MOCK";
        if (unresolved > 0) return "RECONCILIATION_REQUIRED";
        if (confirmed > 0) return "PARTIAL_MOCK";
        if (stops.stream().anyMatch(s -> "EXECUTING".equals(s.get("status")) ||
                "SUCCEEDED".equals(s.get("status")))) return "IN_PROGRESS";
        return "PENDING";
    }
}
