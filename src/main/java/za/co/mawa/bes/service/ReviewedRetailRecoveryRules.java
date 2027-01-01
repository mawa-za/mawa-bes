package za.co.mawa.bes.service;

/** A reviewed recovery may create only the selected due period of a current active agreement. */
public final class ReviewedRetailRecoveryRules {
    private ReviewedRetailRecoveryRules() {}
    public static boolean matches(long currentRevision,String lifecycle,int currentPeriod,String status,
                                  long expectedRevision,int expectedPeriod) {
        return currentRevision>0 && expectedRevision==currentRevision && "ACTIVE".equals(lifecycle)
                && currentPeriod>=0 && currentPeriod<=1200 && currentPeriod==expectedPeriod && "DUE".equals(status);
    }
}
