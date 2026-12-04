package za.co.mawa.bes.service;

import java.time.LocalDate;

/** Fixed retail price preview only; no tax calculation, posting or activation. */
public record ResellerRecurringBillingTerms(String description, String cycle, Long priceCents,
                                           LocalDate firstPeriodStart, Integer paymentTermsDays) {
    public ResellerRecurringBillingTerms {
        if (description == null || description.isBlank() || description.length() > 200)
            throw new IllegalArgumentException("Description must contain 1 to 200 characters");
        if (cycle == null || !java.util.Set.of("MONTHLY", "QUARTERLY", "SEMI_ANNUAL", "ANNUAL").contains(cycle))
            throw new IllegalArgumentException("Unsupported billing frequency");
        if (priceCents == null || priceCents <= 0 || priceCents > 1_000_000_000_000L)
            throw new IllegalArgumentException("Enter a positive price in cents within the supported range");
        if (firstPeriodStart == null || firstPeriodStart.getYear() < 2000 || firstPeriodStart.getYear() > 2098)
            throw new IllegalArgumentException("First period start is required and must be between 2000 and 2098");
        if (paymentTermsDays == null || paymentTermsDays < 0 || paymentTermsDays > 365)
            throw new IllegalArgumentException("Payment terms must be between 0 and 365 days");
        description = description.trim();
    }
    public LocalDate nextBoundary() {
        return firstPeriodStart.plusMonths(switch (cycle) {
            case "MONTHLY" -> 1; case "QUARTERLY" -> 3; case "SEMI_ANNUAL" -> 6; case "ANNUAL" -> 12;
            default -> throw new IllegalStateException("Unsupported billing frequency");
        });
    }
    public LocalDate periodEnd() { return nextBoundary().minusDays(1); }
    public LocalDate previewDueDate() { return nextBoundary().plusDays(paymentTermsDays); }
}
