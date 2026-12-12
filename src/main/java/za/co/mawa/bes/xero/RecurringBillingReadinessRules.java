package za.co.mawa.bes.xero;

import java.time.LocalDate;
import java.util.Objects;

/** Readiness checks only: no money allocation or email delivery. */
public final class RecurringBillingReadinessRules {
    private RecurringBillingReadinessRules() { }
    public static boolean allowed(boolean enabled, String profile, String configuredTenant, String tenant) {
        return enabled && ("dev".equals(profile) || "local".equals(profile)) && tenant != null
                && tenant.matches("[A-Za-z0-9_-]{1,64}") && tenant.equals(configuredTenant);
    }
    public static String evidence(String value) {
        if (value == null || value.isBlank() || value.trim().length() > 255 || value.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Verification evidence required (maximum 255 characters)");
        return value.trim();
    }
    public static boolean fullCreditCandidate(long total, long amount, long available, LocalDate depositDate,
                                               LocalDate invoiceDate, LocalDate today, String reference, String invoiceNo) {
        return total > 0 && amount == total && available == amount && depositDate != null && invoiceDate != null && today != null
                && !depositDate.isBefore(invoiceDate) && !depositDate.isAfter(today)
                && invoiceNo != null && !invoiceNo.isBlank() && Objects.equals(invoiceNo, reference);
    }
}
