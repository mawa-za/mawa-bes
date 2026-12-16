package za.co.mawa.bes.service.v2;

import za.co.mawa.bes.xero.RecurringBillingReadinessRules;
import java.time.LocalDate;

/** Executable dependency-free checks; not a Spring/MySQL or Xero integration test. */
public final class RecurringPaymentCaptureVerification {
    private static int checked;
    private static void check(boolean ok) { checked++; if (!ok) throw new AssertionError("Assertion " + checked); }
    private static void rejects(Runnable r) { checked++; try { r.run(); } catch(IllegalArgumentException ex) { return; } throw new AssertionError("Expected rejection"); }
    private static String hash(String tenant, String invoice, String snapshot, String org, String external, String posting,
            String deposit, String transaction, long amount, LocalDate date, String reference, String account) {
        return RecurringPaymentCaptureRules.approvalHash(tenant,invoice,snapshot,org,external,posting,deposit,transaction,amount,date,reference,account);
    }
    public static void main(String[] args) {
        for (String p : new String[]{null,"local","dev","prod","alpha","beta","dev,prod","LOCAL",""})
            for (String tenant : new String[]{null,"reseller","other","reseller2","RESeller","reseller ","*",""})
                for (boolean flag : new boolean[]{false,true})
                    check(RecurringPaymentCaptureRules.allowed(flag,p,"reseller",tenant)==
                            (flag && ("local".equals(p)||"dev".equals(p)) && "reseller".equals(tenant)));
        check(!RecurringPaymentCaptureRules.allowed(true,"dev","*","reseller"));
        check(RecurringPaymentCaptureRules.independent("operator","creator","issuer"));
        for (String user : new String[]{null,""," ","CREATOR","Issuer","x".repeat(256)})
            check(!RecurringPaymentCaptureRules.independent(user,"creator","issuer"));
        check(!RecurringPaymentCaptureRules.independent("operator",null,"issuer"));
        check(!RecurringPaymentCaptureRules.independent("operator","creator",null));
        LocalDate date=LocalDate.of(2028,2,29);
        String expected=hash("tenant","invoice","snapshot","org","external","posting","DEP-00000001","TXN-00000001",287500,date,"INV-1","account");
        check(expected.length()==64);
        check(expected.equals(hash("tenant","invoice","snapshot","org","external","posting","DEP-00000001","TXN-00000001",287500,date,"INV-1","account")));
        check(expected.equals(RecurringPaymentCaptureRules.requireHash(expected,expected)));
        String[] fields={"tenant","invoice","snapshot","org","external","posting","DEP-00000001","TXN-00000001","INV-1","account"};
        for (int i=0;i<fields.length;i++) {
            String[] f=fields.clone(); f[i]+="-changed";
            String changed=hash(f[0],f[1],f[2],f[3],f[4],f[5],f[6],f[7],287500,date,f[8],f[9]);
            check(!expected.equals(changed)); rejects(()->RecurringPaymentCaptureRules.requireHash(expected,changed));
        }
        check(!expected.equals(hash("tenant","invoice","snapshot","org","external","posting","DEP-00000001","TXN-00000001",287501,date,"INV-1","account")));
        check(!expected.equals(hash("tenant","invoice","snapshot","org","external","posting","DEP-00000001","TXN-00000001",287500,date.plusDays(1),"INV-1","account")));
        rejects(()->RecurringPaymentCaptureRules.requireHash(expected,null));
        rejects(()->RecurringPaymentCaptureRules.requireHash("bad","bad"));
        rejects(()->hash("tenant","invoice","snapshot","org","external","posting","deposit","transaction",0,date,"ref","account"));
        rejects(()->hash("tenant","invoice","snapshot","org","external","posting","deposit","transaction",1,null,"ref","account"));
        for (long amount : new long[]{-1,0,287499,287500,287501})
            for(long available : new long[]{-1,0,287499,287500,287501})
                for(int offset=-2;offset<=3;offset++)
                    for(String reference:new String[]{null,"INV-1","INV-2","inv-1","INV-1 "})
                        check(RecurringBillingReadinessRules.fullCreditCandidate(287500,amount,available,date.plusDays(offset),date,date.plusDays(2),reference,"INV-1") ==
                                (amount==287500 && available==287500 && offset>=0 && offset<=2 && "INV-1".equals(reference)));
        System.out.println("RecurringPaymentCaptureVerification: " + checked + " assertions passed");
    }
}
