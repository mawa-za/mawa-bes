package za.co.mawa.bes.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** A read-only scheduling scenario. Never skips an overdue or unissued period. */
public final class RecurringRetailForecastRules {
    private RecurringRetailForecastRules() {}
    public static final int HORIZON_DAYS = 90;
    public record Selection(String status, List<Integer> indices) {}

    public static Selection select(ResellerRecurringBillingTerms terms, int index, String state, LocalDate today) {
        if (terms == null || today == null || index < 0 || index > 1200)
            throw new IllegalArgumentException("Invalid forecast cursor");
        if ("AWAITING_ISSUE".equals(state)) return new Selection("AWAITING_ISSUE", List.of());
        if (!"DUE".equals(state) && !"NOT_DUE".equals(state))
            throw new IllegalArgumentException("Invalid forecast state");
        LocalDate next = terms.period(index).invoiceDate();
        if (next.isBefore(today)) return new Selection("OVERDUE_CURSOR", List.of());
        if (("DUE".equals(state) && next.isAfter(today)) || ("NOT_DUE".equals(state) && !next.isAfter(today)))
            throw new IllegalArgumentException("Forecast state does not match cursor");
        LocalDate end = today.plusDays(HORIZON_DAYS);
        var indices = new ArrayList<Integer>();
        for (int i = index; i <= 1200; i++) {
            if (!terms.period(i).invoiceDate().isBefore(end)) break;
            indices.add(i);
        }
        // Do not suggest a complete horizon where the supported period ceiling is reached.
        String result = indices.contains(1200) ? "PERIOD_LIMIT" : "SCHEDULED";
        return new Selection(result, List.copyOf(indices));
    }
}
