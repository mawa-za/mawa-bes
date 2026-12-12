package za.co.mawa.bes.xero;

/** Test-only mail eligibility. Never accepts an address from the request as a destination. */
public final class RecurringInvoiceEmailRules {
    private RecurringInvoiceEmailRules() { }
    public static boolean allowed(boolean enabled, boolean queueEnabled, boolean invoiceEnabled,
                                  String profile, String configuredTenant, String tenant) {
        return enabled && queueEnabled && invoiceEnabled && ("local".equals(profile) || "dev".equals(profile))
                && configuredTenant != null && configuredTenant.matches("[A-Za-z0-9_-]{1,64}")
                && configuredTenant.equals(tenant);
    }
    /** An expired or uncertain first attempt must never produce a second transport call. */
    public static boolean dispatchAllowed(int attempt,boolean enabled,boolean queueEnabled,boolean invoiceEnabled,
                                          String profile,String configuredTenant,String tenant,String configuredRecipient,
                                          String mimeRecipient,int totalRecipients,int toRecipients,String subject) {
        return attempt==1 && allowed(enabled,queueEnabled,invoiceEnabled,profile,configuredTenant,tenant)
                && configuredRecipient!=null && !configuredRecipient.isBlank() && configuredRecipient.equals(mimeRecipient)
                && totalRecipients==1 && toRecipients==1 && subject!=null && subject.startsWith("TEST ONLY - Invoice ");
    }
    public static String approvalHash(String snapshotHash, String postingHash, String externalId, String recipient) {
        return RecurringXeroPostingRules.fingerprint("recurring-test-mail-v1", snapshotHash, postingHash, externalId, recipient);
    }
}
