package za.co.mawa.bes.xero;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Objects;

/** Strict, testable comparison of the external ledger with the approved immutable snapshot. */
final class RecurringXeroReadback {
    private RecurringXeroReadback() { }
    /** Strict match; missing fields are not equivalent to zero or empty values. */
    static void verify(RecurringXeroPostingJournal.Snapshot s,ObjectNode payload,JsonNode remote,String externalId) {
        JsonNode invoices=payload.path("Invoices");
        if(!invoices.isArray()||invoices.size()!=1||!invoices.get(0).isObject()) throw new IllegalStateException("Invalid authorised invoice payload");
        JsonNode expected=invoices.get(0);
        if(!externalId.equals(RecurringXeroPostingRules.canonicalUuid(remote.path("InvoiceID").asText(null)))
                ||!text(remote,"Type","ACCREC")||!text(remote,"InvoiceNumber",s.invoiceNo())||!text(remote,"Status","AUTHORISED")
                ||!text(remote,"CurrencyCode","ZAR")||!text(remote,"LineAmountTypes","Exclusive")
                ||!text(remote,"Reference",expected.path("Reference").asText())
                ||!text(remote.path("Contact"),"ContactID",s.contactId())||!date(remote,"DateString",s.date())||!date(remote,"DueDateString",s.due())
                ||!money(remote,"SubTotal",s.net())||!money(remote,"TotalTax",s.tax())||!money(remote,"Total",s.total())
                ||!money(remote,"AmountDue",s.total())||!money(remote,"AmountPaid",0)||!money(remote,"AmountCredited",0))
            throw new IllegalStateException("Xero invoice header, dates, contact or amounts differ from the approved snapshot");
        JsonNode lines=remote.path("LineItems");
        if(!lines.isArray()||lines.size()!=1) throw new IllegalStateException("Xero returned unexpected invoice lines");
        JsonNode line=lines.get(0),expectedLine=expected.path("LineItems").get(0);
        if(!text(line,"Description",s.description())||!text(line,"AccountCode",expectedLine.path("AccountCode").asText())
                ||!text(line,"TaxType",expectedLine.path("TaxType").asText())||!number(line,"Quantity",BigDecimal.ONE)
                ||!money(line,"UnitAmount",s.net())||!money(line,"LineAmount",s.net())||!money(line,"TaxAmount",s.tax())
                ||(line.has("DiscountRate")&&!number(line,"DiscountRate",BigDecimal.ZERO)))
            throw new IllegalStateException("Xero account, tax or line amounts differ from the approved snapshot");
    }
    private static boolean text(JsonNode node,String field,String value){return node.path(field).isTextual()&&Objects.equals(value,node.path(field).asText());}
    private static boolean number(JsonNode node,String field,BigDecimal value){return node.path(field).isNumber()&&node.path(field).decimalValue().compareTo(value)==0;}
    private static boolean money(JsonNode node,String field,long cents){return number(node,field,BigDecimal.valueOf(cents,2));}
    private static boolean date(JsonNode node,String field,LocalDate expected){
        String v=node.path(field).asText("");return v.equals(expected.toString())||v.equals(expected+"T00:00:00")||v.equals(expected+"T00:00:00Z");
    }
}
