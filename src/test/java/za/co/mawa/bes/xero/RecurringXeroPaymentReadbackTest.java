package za.co.mawa.bes.xero;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RecurringXeroPaymentReadbackTest {
    private final ObjectMapper json=new ObjectMapper();
    private ObjectNode payload() throws Exception {return (ObjectNode)json.readTree("""
       {"Payments":[{"Invoice":{"InvoiceID":"invoice"},"Account":{"AccountID":"bank"},"Date":"2025-03-01","Amount":2875.00,"Reference":"MAWA-RBP-example"}]}
       """);}
    private ObjectNode remote() throws Exception {return (ObjectNode)json.readTree("""
       {"PaymentID":"payment","Invoice":{"InvoiceID":"invoice"},"Account":{"AccountID":"bank","Code":"090","CurrencyCode":"ZAR"},"Date":"/Date(1740787200000+0000)/","Amount":2875.00,"BankAmount":2875.00,"CurrencyRate":1.0,"Reference":"MAWA-RBP-example","Status":"AUTHORISED","PaymentType":"ACCRECPAYMENT","HasValidationErrors":false}
       """);}
    private void verify(ObjectNode remote) throws Exception {RecurringXeroPaymentReadback.verify(remote,payload(),"payment","invoice","bank","090");}
    @Test void exactResponseMatches() throws Exception {assertDoesNotThrow(()->verify(remote()));}
    @Test void wrongAmountRejected() throws Exception {var v=remote();v.put("Amount",2874.99);assertThrows(IllegalStateException.class,()->verify(v));}
    @Test void wrongBankAmountRejected() throws Exception {var v=remote();v.put("BankAmount",2874.99);assertThrows(IllegalStateException.class,()->verify(v));}
    @Test void wrongCurrencyRateRejected() throws Exception {var v=remote();v.put("CurrencyRate",2);assertThrows(IllegalStateException.class,()->verify(v));}
    @Test void wrongBankRejected() throws Exception {var v=remote();((ObjectNode)v.path("Account")).put("AccountID","other");assertThrows(IllegalStateException.class,()->verify(v));}
    @Test void wrongInvoiceRejected() throws Exception {var v=remote();((ObjectNode)v.path("Invoice")).put("InvoiceID","other");assertThrows(IllegalStateException.class,()->verify(v));}
    @Test void wrongReferenceRejected() throws Exception {var v=remote();v.put("Reference","other");assertThrows(IllegalStateException.class,()->verify(v));}
    @Test void deletedPaymentRejected() throws Exception {var v=remote();v.put("Status","DELETED");assertThrows(IllegalStateException.class,()->verify(v));}
    @Test void missingFieldRejected() throws Exception {var v=remote();v.remove("BankAmount");assertThrows(IllegalStateException.class,()->verify(v));}
    @Test void wrongDateRejected() throws Exception {var v=remote();v.put("Date","2025-03-02");assertThrows(IllegalStateException.class,()->verify(v));}
    @Test void nonMidnightDateRejected() throws Exception {var v=remote();v.put("Date","/Date(1740787200001+0000)/");assertThrows(IllegalStateException.class,()->verify(v));}
    @Test void invalidPaymentTypeRejected() throws Exception {var v=remote();v.put("PaymentType","ACCPAYPAYMENT");assertThrows(IllegalStateException.class,()->verify(v));}
    @Test void validationErrorRejected() throws Exception {var v=remote();v.put("HasValidationErrors",true);assertThrows(IllegalStateException.class,()->verify(v));}
}
