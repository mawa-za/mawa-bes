package za.co.mawa.bes.service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;

/** Actual issue dates are separate from immutable service-period dates. */
public record RecurringIssueDates(LocalDate invoiceDate, LocalDate dueDate) {
    public static boolean allowed(String tenants, String tenant) {
        return tenant != null && !tenant.isBlank() && tenants != null
                && Arrays.stream(tenants.split(",")).map(String::trim).anyMatch(tenant::equals);
    }
    public static RecurringIssueDates resolve(LocalDate scheduled, LocalDate scheduledDue, LocalDate today,
                                               LocalDate confirmed, boolean catchupAllowed) {
        if (scheduled == null || scheduledDue == null || today == null)
            throw new IllegalArgumentException("Billing dates required");
        long terms = ChronoUnit.DAYS.between(scheduled, scheduledDue);
        if (terms < 0 || terms > 365 || scheduled.isAfter(today))
            throw new IllegalArgumentException("Invalid or future billing dates");
        if (confirmed != null && !today.equals(confirmed))
            throw new IllegalArgumentException("Issuance date changed; reload agreement");
        if (scheduled.isBefore(today) && (!catchupAllowed || !today.equals(confirmed)))
            throw new IllegalArgumentException("Historical issuance requires an enabled test tenant and explicit confirmation of today's date");
        return new RecurringIssueDates(today, today.plusDays(terms));
    }
}
