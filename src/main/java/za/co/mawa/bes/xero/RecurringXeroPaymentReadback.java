package za.co.mawa.bes.xero;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/** Strict, fail-closed read-back of a single ZAR customer invoice payment. */
final class RecurringXeroPaymentReadback {
    private RecurringXeroPaymentReadback() { }
    static void verify(JsonNode remote,ObjectNode payload,String id,String external,String account,String code) {
        JsonNode rows=payload.path("Payments");
        if(!rows.isArray()||rows.size()!=1) throw new IllegalStateException("Invalid authorised payment payload");
        JsonNode p=rows.get(0);
        JsonNode amount=p.path("Amount");
        if(!amount.isNumber()||amount.decimalValue().signum()<=0||!external.equals(p.path("Invoice").path("InvoiceID").asText())
                ||!account.equals(p.path("Account").path("AccountID").asText())) throw new IllegalStateException("Invalid payment identity or amount");
        if(!id.equals(remote.path("PaymentID").asText())||!external.equals(remote.path("Invoice").path("InvoiceID").asText())
                ||!account.equals(remote.path("Account").path("AccountID").asText())||!code.equals(remote.path("Account").path("Code").asText())
                ||!"ZAR".equals(remote.path("Account").path("CurrencyCode").asText())
                ||!"ACCRECPAYMENT".equals(remote.path("PaymentType").asText())||!"AUTHORISED".equals(remote.path("Status").asText())
                ||!p.path("Reference").isTextual()||p.path("Reference").asText().isBlank()||!p.path("Reference").asText().equals(remote.path("Reference").asText())
                ||!number(remote.path("Amount"),amount.decimalValue())||!number(remote.path("BankAmount"),amount.decimalValue())
                ||!number(remote.path("CurrencyRate"),BigDecimal.ONE)||!date(remote.path("Date"),p.path("Date").asText())
                ||remote.path("HasValidationErrors").asBoolean(false)||remote.path("HasErrors").asBoolean(false))
            throw new IllegalStateException("External payment differs from authorised payload");
    }
    static boolean date(JsonNode node,String expected) {
        try {
            LocalDate day=LocalDate.parse(expected);
            String v=node.asText("");
            if(v.equals(expected)||v.equals(expected+"T00:00:00")||v.equals(expected+"T00:00:00Z")) return true;
            if(!v.matches("/Date\\(-?[0-9]+(?:[+]0000)?\\)/")) return false;
            String millis=v.substring(6,v.length()-2).replaceFirst("[+]0000$","");
            return Instant.ofEpochMilli(Long.parseLong(millis)).equals(day.atStartOfDay().toInstant(ZoneOffset.UTC));
        }catch(RuntimeException invalid){return false;}
    }
    static boolean number(JsonNode n,BigDecimal value){return n.isNumber()&&n.decimalValue().compareTo(value)==0;}
}
