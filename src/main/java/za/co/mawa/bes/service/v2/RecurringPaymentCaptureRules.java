package za.co.mawa.bes.service.v2;

import za.co.mawa.bes.xero.RecurringBillingReadinessRules;
import za.co.mawa.bes.xero.RecurringXeroPostingRules;
import java.time.LocalDate;

/** Deterministic guard rules for the isolated recurring EFT path. */
public final class RecurringPaymentCaptureRules {
    private RecurringPaymentCaptureRules() { }

    public static boolean allowed(boolean enabled, String profile, String configuredTenant, String tenant) {
        return RecurringBillingReadinessRules.allowed(enabled, profile, configuredTenant, tenant);
    }

    public static boolean independent(String operator, String creator, String issuer) {
        return operator != null && !operator.isBlank() && operator.length() <= 255
                && creator != null && !creator.isBlank() && issuer != null && !issuer.isBlank()
                && !operator.equalsIgnoreCase(creator) && !operator.equalsIgnoreCase(issuer);
    }

    public static String approvalHash(String tenant, String invoiceId, String snapshotHash,
            String organisation, String xeroInvoiceId, String postingHash, String depositId,
            String transactionId, long amountCents, LocalDate date, String reference, String accountNumber) {
        if (date == null || amountCents <= 0) throw new IllegalArgumentException("Valid bank credit required");
        return RecurringXeroPostingRules.fingerprint("recurring-local-eft-v1", tenant, invoiceId, snapshotHash,
                organisation, xeroInvoiceId, postingHash, depositId, transactionId,
                Long.toString(amountCents), date.toString(), reference, accountNumber);
    }

    public static String requireHash(String expected, String supplied) {
        if (expected == null || !expected.matches("[a-f0-9]{64}") || !expected.equals(supplied))
            throw new IllegalArgumentException("Review the current exact bank credit before capture");
        return supplied;
    }
}
