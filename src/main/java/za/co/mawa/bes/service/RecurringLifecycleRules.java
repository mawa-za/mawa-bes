package za.co.mawa.bes.service;

/** Operational hold preserves the original schedule; cancellation is terminal. */
public final class RecurringLifecycleRules {
    private RecurringLifecycleRules() {}
    public static String target(String state, String action) {
        if (state == null || action == null) throw new IllegalArgumentException("Lifecycle action required");
        if ("ACTIVE".equals(state) && "SUSPEND".equals(action)) return "SUSPENDED";
        if ("SUSPENDED".equals(state) && "REACTIVATE".equals(action)) return "ACTIVE";
        if (("ACTIVE".equals(state) || "SUSPENDED".equals(state)) && "CANCEL".equals(action)) return "CANCELLED";
        throw new IllegalArgumentException("Invalid lifecycle transition");
    }
}
