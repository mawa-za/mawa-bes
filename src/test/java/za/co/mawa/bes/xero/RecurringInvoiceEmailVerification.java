package za.co.mawa.bes.xero;

/** Standalone JDK 17 verification; no database, provider, or framework required. */
public class RecurringInvoiceEmailVerification {
    private static int assertions;
    private static void check(boolean value, String reason) {
        assertions++;
        if(!value) throw new AssertionError(reason);
    }
    public static void main(String[] args) {
        String[] profiles={"dev","local","prod","dev,prod","",null};
        String[] tenants={"qa_tenant","other","QA_TENANT","",null};
        String[] configured={"qa_tenant","other","*","qa_tenant,other","",null};
        for(boolean enabled:new boolean[]{false,true})
            for(boolean queue:new boolean[]{false,true})
                for(boolean invoice:new boolean[]{false,true})
                    for(String profile:profiles)
                        for(String config:configured)
                            for(String tenant:tenants) {
                                boolean expected=enabled&&queue&&invoice&&("dev".equals(profile)||"local".equals(profile))
                                        &&("qa_tenant".equals(config)||"other".equals(config))&&config.equals(tenant);
                                check(RecurringInvoiceEmailRules.allowed(enabled,queue,invoice,profile,config,tenant)==expected,"Environment gating");
                            }
        String to="test@example.invalid";
        String[] recipients={to,"TEST@example.invalid","other@example.invalid","",null};
        String[] subjects={"TEST ONLY - Invoice INV-1","Invoice INV-1","",null};
        for(int attempt:new int[]{0,1,2,5})
            for(String recipient:recipients)
                for(int all:new int[]{0,1,2})
                    for(int direct:new int[]{0,1,2})
                        for(String subject:subjects) {
                            boolean expected=attempt==1&&to.equals(recipient)&&all==1&&direct==1&&"TEST ONLY - Invoice INV-1".equals(subject);
                            check(RecurringInvoiceEmailRules.dispatchAllowed(attempt,true,true,true,"dev","qa_tenant","qa_tenant",to,recipient,all,direct,subject)==expected,"Dispatch gating");
                        }
        check(!RecurringInvoiceEmailRules.dispatchAllowed(1,false,true,true,"dev","qa_tenant","qa_tenant",to,to,1,1,subjects[0]),"Disabled dispatch");
        check(!RecurringInvoiceEmailRules.dispatchAllowed(1,true,true,true,"prod","qa_tenant","qa_tenant",to,to,1,1,subjects[0]),"Production dispatch");
        check(!RecurringInvoiceEmailRules.dispatchAllowed(1,true,true,true,"dev","qa_tenant","qa_tenant",null,to,1,1,subjects[0]),"Missing configured address");
        check(!RecurringInvoiceEmailRules.dispatchAllowed(1,true,true,true,"dev","qa_tenant","qa_tenant","","",1,1,subjects[0]),"Empty configured address");
        String hash=RecurringInvoiceEmailRules.approvalHash("snapshot","posting","external",to);
        check(hash.matches("[a-f0-9]{64}"),"Fingerprint encoding");
        check(hash.equals(RecurringInvoiceEmailRules.approvalHash("snapshot","posting","external",to)),"Stable fingerprint");
        check(!hash.equals(RecurringInvoiceEmailRules.approvalHash("changed","posting","external",to)),"Changed invoice");
        check(!hash.equals(RecurringInvoiceEmailRules.approvalHash("snapshot","changed","external",to)),"Changed posting");
        check(!hash.equals(RecurringInvoiceEmailRules.approvalHash("snapshot","posting","changed",to)),"Changed external ID");
        check(!hash.equals(RecurringInvoiceEmailRules.approvalHash("snapshot","posting","external","other@example.invalid")),"Changed recipient");
        check(!RecurringInvoiceEmailRules.approvalHash("ab","c","d",to).equals(RecurringInvoiceEmailRules.approvalHash("a","bc","d",to)),"Field boundary separation");
        System.out.println("Phase 7E email rules: " + assertions + " assertions passed");
    }
}
