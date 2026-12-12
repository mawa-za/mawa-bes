package za.co.mawa.bes.xero;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;

/** Executable with the standard Java compiler and the application's Spring/Jackson dependencies. */
public final class RecurringXeroVerification {
    private static final String ORG="00000000-0000-4000-8000-000000000001", ORG2="00000000-0000-4000-8000-000000000002";
    private static final String CONTACT="00000000-0000-4000-8000-000000000003", EXTERNAL="00000000-0000-4000-8000-000000000004";
    private static int checks;
    private static void check(boolean value,String label) { checks++;if(!value)throw new AssertionError(label); }
    private static void rejects(Runnable action,String label) {
        boolean denied=false;
        try{action.run();}catch(IllegalArgumentException|IllegalStateException|ArithmeticException expected){denied=true;}
        check(denied,label);
    }
    public static int run() throws Exception {
        checks=0;
        String pairs="reseller="+ORG+",other="+ORG2;
        check(RecurringXeroPostingRules.allowed(true,"dev",pairs,"reseller",ORG),"exact dev pair");
        check(RecurringXeroPostingRules.allowed(true,"local",pairs,"other",ORG2),"exact local pair");
        check(!RecurringXeroPostingRules.allowed(false,"dev",pairs,"reseller",ORG),"default disabled");
        for(String profile:List.of("prod","production","alpha","beta","dev,prod","","DEV"))
            check(!RecurringXeroPostingRules.allowed(true,profile,pairs,"reseller",ORG),"excluded profile: "+profile);
        for(String malformed:List.of("", "*= "+ORG, "reseller="+ORG+",", "reseller="+ORG+",reseller="+ORG2,
                "reseller="+ORG+",other="+ORG, "reseller=not-uuid", "reseller="+ORG+",broken"))
            check(!RecurringXeroPostingRules.allowed(true,"dev",malformed,"reseller",ORG),"malformed allowlist");
        check(!RecurringXeroPostingRules.allowed(true,"dev",pairs,"reseller",ORG2),"wrong organisation");
        check(!RecurringXeroPostingRules.allowed(true,"dev",pairs,"reseller-extra",ORG),"no prefix match");
        check(!RecurringXeroPostingRules.allowed(true,"dev",pairs,"Reseller",ORG),"exact tenant case");
        rejects(()->RecurringXeroPostingRules.canonicalUuid("1-1-1-1-1"),"noncanonical UUID");
        for(long net=100;net<=10000;net+=100){
            long tax=BigDecimal.valueOf(net).multiply(new BigDecimal("15")).movePointLeft(2)
                    .setScale(0,java.math.RoundingMode.HALF_UP).longValueExact();
            RecurringXeroPostingRules.verifyStandardAmounts(net,tax,net+tax,new BigDecimal("15.0000"));
            check(true,"valid VAT arithmetic");
            rejects(()->RecurringXeroPostingRules.verifyStandardAmounts(100,14,114,new BigDecimal("15")),"wrong tax");
        }
        RecurringXeroPostingRules.verifyStandardAmounts(103,15,118,new BigDecimal("15"));check(true,"round down");
        RecurringXeroPostingRules.verifyStandardAmounts(110,17,127,new BigDecimal("15"));check(true,"half-up");
        rejects(()->RecurringXeroPostingRules.verifyStandardAmounts(100,15,114,new BigDecimal("15")),"wrong gross");
        rejects(()->RecurringXeroPostingRules.verifyStandardAmounts(100,0,100,BigDecimal.ZERO),"zero treatment excluded");
        rejects(()->RecurringXeroPostingRules.verifyStandardAmounts(-100,15,-85,new BigDecimal("15")),"negative net");
        rejects(()->RecurringXeroPostingRules.verifyStandardAmounts(Long.MAX_VALUE,Long.MAX_VALUE,0,new BigDecimal("100")),"overflow");
        String hash=RecurringXeroPostingRules.fingerprint("ab","c",null);
        check(hash.length()==64&&hash.equals(RecurringXeroPostingRules.fingerprint("ab","c",null)),"stable hash");
        check(!hash.equals(RecurringXeroPostingRules.fingerprint("a","bc",null)),"length prefix");
        check(!hash.equals(RecurringXeroPostingRules.fingerprint("ab","c","")),"null differs from empty");
        check(!hash.equals(RecurringXeroPostingRules.fingerprint("c","ab",null)),"ordered fields");
        ObjectMapper mapper=new ObjectMapper();
        var selection=new RecurringXeroPostingJournal.Selection("reseller","client","assignment",0,"invoice-001");
        var snap=new RecurringXeroPostingJournal.Snapshot(selection,1,"INV-001","source","partner","10025",CONTACT,"product",
                "MAWA subscription",LocalDate.parse("2027-01-01"),LocalDate.parse("2027-01-31"),LocalDate.parse("2027-02-01"),
                LocalDate.parse("2027-03-03"),250000,37500,287500,new BigDecimal("15"),"creator","issuer","vat-policy");
        var payload=mapper.createObjectNode();var expected=payload.putArray("Invoices").addObject();
        expected.put("Reference","MAWA-RB-invoice-001");expected.putArray("LineItems").addObject().put("AccountCode","200").put("TaxType","OUTPUT");
        var remote=(ObjectNode)mapper.readTree("""
            {"InvoiceID":"%s","Type":"ACCREC","InvoiceNumber":"INV-001","Status":"AUTHORISED","CurrencyCode":"ZAR",
            "LineAmountTypes":"Exclusive","Reference":"MAWA-RB-invoice-001","Contact":{"ContactID":"%s"},
            "DateString":"2027-02-01T00:00:00","DueDateString":"2027-03-03T00:00:00","SubTotal":2500,
            "TotalTax":375,"Total":2875,"AmountDue":2875,"AmountPaid":0,"AmountCredited":0,
            "LineItems":[{"Description":"MAWA subscription","AccountCode":"200","TaxType":"OUTPUT","Quantity":1,
            "UnitAmount":2500,"LineAmount":2500,"TaxAmount":375,"DiscountRate":0}]}
            """.formatted(EXTERNAL,CONTACT));
        RecurringXeroReadback.verify(snap,payload,remote,EXTERNAL);check(true,"exact match");
        for(String field:List.of("InvoiceID","Type","InvoiceNumber","Status","CurrencyCode","LineAmountTypes","Reference","Contact",
                "DateString","DueDateString","SubTotal","TotalTax","Total","AmountDue","AmountPaid","AmountCredited","LineItems")){
            var altered=remote.deepCopy();altered.remove(field);rejects(()->RecurringXeroReadback.verify(snap,payload,altered,EXTERNAL),"missing "+field);
        }
        for(Consumer<ObjectNode> change:List.<Consumer<ObjectNode>>of(r->r.put("Total",2874.99),r->r.put("Status","DRAFT"),r->r.put("CurrencyCode","USD"),
                r->r.put("DateString","2027-02-02"),r->r.put("DueDateString","2027-03-04"),r->r.put("AmountPaid",1),r->r.put("AmountCredited",1),
                r->r.put("Reference","OTHER"),r->r.put("AmountDue",2874),r->((ObjectNode)r.path("Contact")).put("ContactID",ORG2),
                r->r.withArray("LineItems").addObject(),r->r.put("Total","2875"))){
            var altered=remote.deepCopy();change.accept(altered);rejects(()->RecurringXeroReadback.verify(snap,payload,altered,EXTERNAL),"header mismatch");
        }
        for(String field:List.of("Description","AccountCode","TaxType","Quantity","UnitAmount","LineAmount","TaxAmount")){
            var altered=remote.deepCopy();((ObjectNode)altered.path("LineItems").get(0)).remove(field);
            rejects(()->RecurringXeroReadback.verify(snap,payload,altered,EXTERNAL),"missing line "+field);
        }
        for(Consumer<ObjectNode> change:List.<Consumer<ObjectNode>>of(l->l.put("AccountCode","999"),l->l.put("TaxType","NONE"),l->l.put("Quantity",2),
                l->l.put("UnitAmount",2501),l->l.put("TaxAmount",374),l->l.put("LineAmount",2499),l->l.put("DiscountRate",1),l->l.put("Description","Other"))){
            var altered=remote.deepCopy();change.accept((ObjectNode)altered.path("LineItems").get(0));
            rejects(()->RecurringXeroReadback.verify(snap,payload,altered,EXTERNAL),"line mismatch");
        }
        return checks;
    }
    public static void main(String[] args)throws Exception {System.out.println(run()+" recurring Xero assertions passed");}
}
