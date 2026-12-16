package za.co.mawa.bes.xero;

import java.time.LocalDate;

/** Standalone JDK-only assertions; no DB writes or external calls. */
public class RecurringBillingReadinessVerification {
    private static int checks;
    private static void check(boolean value) { checks++; if (!value) throw new AssertionError("Assertion " + checks); }
    public static void main(String[] args) {
        for (boolean enabled : new boolean[]{true,false})
            for(String profile:new String[]{"local","dev","prod","dev,prod","DEV","",null})
                for(String configured:new String[]{"reseller-test","other","*","",null})
                    for(String tenant:new String[]{"reseller-test","other","*","",null}) {
                        boolean expected=enabled && ("local".equals(profile)||"dev".equals(profile)) && tenant!=null
                                && tenant.matches("[A-Za-z0-9_-]{1,64}") && tenant.equals(configured);
                        check(RecurringBillingReadinessRules.allowed(enabled,profile,configured,tenant)==expected);
                    }
        LocalDate invoice=LocalDate.of(2028,2,29), today=invoice.plusDays(10);
        for(long total:new long[]{-1,0,1,100,287500,Long.MAX_VALUE})
            for(long amount:new long[]{-1,0,1,100,287500,Long.MAX_VALUE})
                for(long available:new long[]{-1,0,1,100,287500,Long.MAX_VALUE})
                    for(LocalDate date:new LocalDate[]{invoice.minusDays(1),invoice,today,today.plusDays(1),null})
                        for(String ref:new String[]{"INV-1","inv-1"," INV-1","INV-10","",null}) {
                            boolean expected=total>0&&amount==total&&available==amount&&date!=null&&!date.isBefore(invoice)&&!date.isAfter(today)&&"INV-1".equals(ref);
                            check(RecurringBillingReadinessRules.fullCreditCandidate(total,amount,available,date,invoice,today,ref,"INV-1")==expected);
                        }
        check("AGR-1".equals(RecurringBillingReadinessRules.evidence(" AGR-1 ")));
        check("x".repeat(255).equals(RecurringBillingReadinessRules.evidence("x".repeat(255))));
        for(String invalid:new String[]{null,""," ","x".repeat(256),"a\nb","a\rb","a\tb"}) {
            boolean rejected=false;try {RecurringBillingReadinessRules.evidence(invalid);} catch(IllegalArgumentException ex) {rejected=true;}check(rejected);
        }
        check(!RecurringBillingReadinessRules.fullCreditCandidate(1,1,1,invoice,invoice,today,"", ""));
        check(!RecurringBillingReadinessRules.fullCreditCandidate(1,1,1,invoice,null,today,"INV-1", "INV-1"));
        System.out.println("Passed " + checks + " assertions");
    }
}
