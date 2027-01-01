package za.co.mawa.bes.service;

import java.time.LocalDate;

/** Fixed retail price preview only; no tax calculation, posting or activation. */
public record ResellerRecurringBillingTerms(String description, String cycle, Long priceCents,
                                           LocalDate firstPeriodStart, Integer paymentTermsDays, String billingTiming) {
    public ResellerRecurringBillingTerms(String description,String cycle,Long priceCents,
            LocalDate firstPeriodStart,Integer paymentTermsDays) {
        this(description,cycle,priceCents,firstPeriodStart,paymentTermsDays,"ARREARS");
    }
    public boolean advance() { return "ADVANCE_FIXED".equals(billingTiming); }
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
        if (billingTiming == null) billingTiming = "ARREARS"; // compatibility with old clients
        if (!java.util.Set.of("ARREARS","ADVANCE_FIXED").contains(billingTiming))
            throw new IllegalArgumentException("Unsupported retail billing timing");
        description = description.trim();
    }
    private int monthsPerPeriod() {
        return switch (cycle) {
            case "MONTHLY" -> 1; case "QUARTERLY" -> 3; case "SEMI_ANNUAL" -> 6; case "ANNUAL" -> 12;
            default -> throw new IllegalStateException("Unsupported billing frequency");
        };
    }

    /** Each boundary is derived from the original start, not the previous clamped date. */
    public record BillingPeriod(LocalDate start, LocalDate end, LocalDate invoiceDate, LocalDate dueDate) {}

    public BillingPeriod period(int index) {
        if (index < 0 || index > 1200) throw new IllegalArgumentException("Period index must be between 0 and 1200");
        long months = monthsPerPeriod();
        LocalDate start = firstPeriodStart.plusMonths(months * index);
        LocalDate next = firstPeriodStart.plusMonths(months * (index + 1L));
        LocalDate invoiceDate = advance() ? start : next;
        return new BillingPeriod(start, next.minusDays(1), invoiceDate, invoiceDate.plusDays(paymentTermsDays));
    }

    public LocalDate nextBoundary() { return period(0).end().plusDays(1); }
    public LocalDate periodEnd() { return period(0).end(); }
    public LocalDate previewDueDate() { return period(0).dueDate(); }
}
