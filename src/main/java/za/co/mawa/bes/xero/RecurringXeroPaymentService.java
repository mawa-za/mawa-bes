package za.co.mawa.bes.xero;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.service.UserAccessService;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Explicit isolated-test payment release; never routes through the ordinary Xero queue. */
@Service
public class RecurringXeroPaymentService {
    private final RecurringXeroPaymentJournal journal;
    private final RecurringXeroPostingJournal invoices;
    private final XeroAccountingConfigurationService accounting;
    private final XeroIntegrationSettingsService settings;
    private final XeroAuthService auth;
    private final XeroInvoicePushService transport;
    private final UserAccessService access;
    private final ObjectMapper json;
    @Value("${mawa.recurring-billing.retail-xero-payment-test-enabled:false}") private boolean enabled;
    @Value("${mawa.recurring-billing.retail-xero-test-enabled:false}") private boolean invoiceEnabled;
    @Value("${mawa.recurring-billing.retail-xero-test-pairs:}") private String pairs;
    @Value("${spring.profiles.active:}") private String profile;
    public RecurringXeroPaymentService(RecurringXeroPaymentJournal journal,RecurringXeroPostingJournal invoices,
            XeroAccountingConfigurationService accounting,XeroIntegrationSettingsService settings,XeroAuthService auth,
            XeroInvoicePushService transport,UserAccessService access,ObjectMapper json) {
        this.journal=journal;this.invoices=invoices;this.accounting=accounting;this.settings=settings;
        this.auth=auth;this.transport=transport;this.access=access;this.json=json;
    }
    public boolean available(String role) {
        String tenant=TenantContext.getCurrentTenant();
        return enabled && tenant!=null && !UserContext.isPlatformSession() && !UserContext.isBackgroundSession()
            && UserContext.getHandoffId()==null && UserContext.getSupportGrantId()==null && !UserContext.isExternalTransactionsBlocked()
            && access.hasPermission("reseller-recurring-billing-xero-payment-test",role)
            && RecurringXeroPostingRules.allowed(invoiceEnabled,profile,pairs,tenant,auth.getXeroProperty(tenant,XeroUtils.XERO_TENANT_ID));
    }
    private String require(RecurringXeroPostingJournal.Selection s,String org,String role) {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("External posting must not run inside a database transaction");
        if(!available(role)||!s.tenant().equals(TenantContext.getCurrentTenant())||!org.equals(auth.getXeroProperty(s.tenant(),XeroUtils.XERO_TENANT_ID)))
            throw new AccessDeniedException("Explicit test organisation and permission required");
        access.assertExternalTransactionAllowed("RECURRING-XERO-PAYMENT-TEST");
        String actor=UserContext.getCurrentUserId();
        if(actor==null||actor.isBlank()||actor.length()>255) throw new AccessDeniedException("Authenticated employee required");
        return actor;
    }
    private record Prepared(RecurringXeroPaymentJournal.Payment payment,String account,String code,ObjectNode payload,String hash) { }
    private static String identity(RecurringXeroPostingJournal.Selection s){return "recurring-payment-create:"+s.tenant()+":"+s.invoiceId();}
    private static String hash(RecurringXeroPaymentJournal.Payment p,String org,String account,String code,String payload){
        return RecurringXeroPostingRules.fingerprint(p.invoiceId(),p.paymentId(),p.cashupId(),p.approvalId(),p.approver(),p.depositId(),Long.toString(p.amount()),p.date().toString(),p.capturedBy(),org,account,code,payload);
    }
    private Prepared prepare(RecurringXeroPostingJournal.Selection s,String org,String external,String role,Consumer<LocalDate> coverage,String token) throws IOException {
        var p=journal.approved(s,org,external,role,coverage);
        var mapping=settings.accountingMapping();
        if(mapping==null||!mapping.matchesOrganisation(org)||!settings.isInvoiceIntegrationEnabled()) throw new IllegalStateException("Valid enabled Xero accounting mapping required");
        String account=RecurringXeroPostingRules.canonicalUuid(mapping.paymentAccountId());
        String code=mapping.paymentAccountCode();
        JsonNode bank=one(accounting.get("Accounts/"+account,token,org),"Accounts");
        if(!account.equals(bank.path("AccountID").asText())||!code.equals(bank.path("Code").asText())||!"ACTIVE".equals(bank.path("Status").asText())||!"BANK".equals(bank.path("Type").asText())||!"ZAR".equals(bank.path("CurrencyCode").asText()))
            throw new IllegalStateException("Active mapped ZAR bank account required");
        verifyInvoice(s,org,external,token,p.amount(),false,null);
        ObjectNode payload=json.createObjectNode();ObjectNode line=payload.putArray("Payments").addObject();
        line.putObject("Invoice").put("InvoiceID",external);line.putObject("Account").put("AccountID",account);
        line.put("Date",p.date().toString());line.put("Amount",BigDecimal.valueOf(p.amount(),2));line.put("Reference","MAWA-RBP-"+s.invoiceId());
        return new Prepared(p,account,code,payload,hash(p,org,account,code,payload.toString()));
    }
    private void verifyInvoice(RecurringXeroPostingJournal.Selection s,String org,String external,String token,long amount,boolean paid,String paymentId)throws IOException {
        var record=invoices.entry(s);
        if(record==null||!"POSTED".equals(record.status())||!org.equals(record.organisation())||!external.equals(record.externalId())) throw new IllegalStateException("Invoice posting journal changed");
        JsonNode remote=one(accounting.get("Invoices/"+external,token,org),"Invoices");
        JsonNode expected=json.readTree(record.payload()).path("Invoices").path(0);
        JsonNode lines=remote.path("LineItems");JsonNode expectedLine=expected.path("LineItems").path(0);
        if(remote.path("HasErrors").asBoolean(false)||remote.path("HasValidationErrors").asBoolean(false)||!external.equals(remote.path("InvoiceID").asText())||!"ACCREC".equals(remote.path("Type").asText())||!"ZAR".equals(remote.path("CurrencyCode").asText())
                ||!"Exclusive".equals(remote.path("LineAmountTypes").asText())||!expected.path("InvoiceNumber").asText().equals(remote.path("InvoiceNumber").asText())
                ||!expected.path("Contact").path("ContactID").asText().equals(remote.path("Contact").path("ContactID").asText())
                ||!expected.path("Reference").asText().equals(remote.path("Reference").asText())
                ||!date(remote.path("DateString"),expected.path("Date").asText())||!date(remote.path("DueDateString"),expected.path("DueDate").asText())
                ||!number(remote.path("SubTotal"),expectedLine.path("UnitAmount").decimalValue())
                ||!number(remote.path("TotalTax"),BigDecimal.valueOf(amount,2).subtract(expectedLine.path("UnitAmount").decimalValue()))
                ||!money(remote,"Total",amount)||!money(remote,"AmountDue",paid?0:amount)||!money(remote,"AmountPaid",paid?amount:0)||!money(remote,"AmountCredited",0)
                ||!(paid?"PAID":"AUTHORISED").equals(remote.path("Status").asText())||!lines.isArray()||lines.size()!=1
                ||!expectedLine.path("Description").asText().equals(lines.get(0).path("Description").asText())
                ||!expectedLine.path("AccountCode").asText().equals(lines.get(0).path("AccountCode").asText())
                ||!expectedLine.path("TaxType").asText().equals(lines.get(0).path("TaxType").asText())
                ||!number(lines.get(0).path("LineAmount"),expectedLine.path("UnitAmount").decimalValue())
                ||!number(lines.get(0).path("TaxAmount"),BigDecimal.valueOf(amount,2).subtract(expectedLine.path("UnitAmount").decimalValue()))
                ||(lines.get(0).has("DiscountRate")&&!number(lines.get(0).path("DiscountRate"),BigDecimal.ZERO))
                ||!number(lines.get(0).path("UnitAmount"),expectedLine.path("UnitAmount").decimalValue())||!number(lines.get(0).path("Quantity"),BigDecimal.ONE))
            throw new IllegalStateException("External invoice no longer matches approved settlement");
        for(String field:java.util.List.of("CreditNotes","Prepayments","Overpayments")) {
            JsonNode allocations=remote.path(field);
            if(!allocations.isMissingNode()&&(!allocations.isArray()||!allocations.isEmpty())) throw new IllegalStateException("Unexpected external credit or allocation");
        }
        if(remote.has("CurrencyRate")&&!number(remote.path("CurrencyRate"),BigDecimal.ONE)) throw new IllegalStateException("Unexpected currency rate");
        JsonNode payments=remote.path("Payments");
        if((paid&&(!payments.isArray()||payments.size()!=1||!paymentId.equals(payments.get(0).path("PaymentID").asText())))||(!paid&&!payments.isMissingNode()&&(!payments.isArray()||!payments.isEmpty()))) throw new IllegalStateException("Unexpected external payment history");
    }
    private static boolean date(JsonNode node,String expected) {return RecurringXeroPaymentReadback.date(node,expected);}
    private static boolean number(JsonNode n,BigDecimal v){return RecurringXeroPaymentReadback.number(n,v);}
    private static boolean money(JsonNode n,String key,long cents){return number(n.path(key),BigDecimal.valueOf(cents,2));}
    private static JsonNode one(JsonNode root,String field){JsonNode rows=root.path(field);if(!rows.isArray()||rows.size()!=1||!rows.get(0).isObject())throw new IllegalStateException("Expected exactly one Xero record");return rows.get(0);}
    private Map<String,Object> state(RecurringXeroPostingJournal.Selection s,String org,String external){
        var e=journal.entry(s);var r=new LinkedHashMap<String,Object>();r.put("invoiceId",s.invoiceId());r.put("testOnly",true);r.put("retryAllowed",false);
        if(e!=null&&(!org.equals(e.organisation())||!external.equals(e.externalInvoice())))throw new IllegalStateException("Reservation organisation or invoice changed");
        r.put("status",e==null?"NOT_RESERVED":e.status());r.put("xeroPaymentId",e==null?null:e.externalPayment());r.put("outcome",e==null?null:e.outcome());return r;
    }
    public Map<String,Object> execute(RecurringXeroPostingJournal.Selection s,String org,String external,String role,String action,String approvedHash,String evidence,Consumer<LocalDate> coverage)throws IOException {
        String operator=require(s,org,role);
        if("status".equals(action))return state(s,org,external);
        var entry=journal.entry(s);
        if(entry!=null) {
            if(!"reconcile".equals(action)||"POSTED".equals(entry.status()))return state(s,org,external);
            if(!org.equals(entry.organisation())||!external.equals(entry.externalInvoice()))throw new IllegalStateException("Reservation mismatch");
            var p=journal.approved(s,org,external,role,coverage);
            if(!entry.hash().equals(hash(p,org,entry.accountId(),entry.accountCode(),entry.payload()))||!entry.key().equals(XeroInvoicePushService.operationIdempotencyKey(org,identity(s))))throw new IllegalStateException("Reservation integrity failure");
            String token=auth.refreshAccessToken(s.tenant());
            JsonNode remote=one(accounting.get("Invoices/"+external,token,org),"Invoices");JsonNode list=remote.path("Payments");
            if(!list.isArray()||list.size()!=1){journal.uncertain(s,entry.hash(),operator);return state(s,org,external);}
            try {
            String id=RecurringXeroPostingRules.canonicalUuid(list.get(0).path("PaymentID").asText(null));
            RecurringXeroPaymentReadback.verify(one(accounting.get("Payments/"+id,token,org),"Payments"),(ObjectNode)json.readTree(entry.payload()),id,external,entry.accountId(),entry.accountCode());
            verifyInvoice(s,org,external,token,p.amount(),true,id);require(s,org,role);journal.confirm(s,org,external,role,coverage,p,entry,id,operator);
            }catch(IllegalArgumentException|IllegalStateException mismatch){journal.uncertain(s,entry.hash(),operator);}
            return state(s,org,external);
        }
        if(!"preview".equals(action)&&!"submit".equals(action))return state(s,org,external);
        String token=auth.refreshAccessToken(s.tenant());Prepared p=prepare(s,org,external,role,coverage,token);
        if("preview".equals(action))return Map.of("invoiceId",s.invoiceId(),"testOnly",true,"status","PREVIEW_ONLY","approvalHash",p.hash(),"organisationId",org,"accountCode",p.code(),"amountCents",p.payment().amount(),"paymentDate",p.payment().date(),"cashupApprovalId",p.payment().approvalId());
        if(!p.hash().equals(approvedHash)||evidence==null||evidence.isBlank()||evidence.trim().length()>255||operator.equalsIgnoreCase(p.payment().capturedBy()))throw new AccessDeniedException("Independent reviewed payment authorisation required");
        require(s,org,role);journal.reserve(s,org,external,role,coverage,p.payment(),p.account(),p.code(),p.hash(),p.payload().toString(),XeroInvoicePushService.operationIdempotencyKey(org,identity(s)),operator,evidence.trim());
        try {
            var reserved=journal.entry(s);
            if(reserved==null||!p.hash().equals(reserved.hash())||!"RESERVED".equals(reserved.status())) throw new IllegalStateException("Original reservation not found");
            require(s,org,role);Prepared current=prepare(s,org,external,role,coverage,token);
            if(!p.hash().equals(current.hash()))throw new IllegalStateException("Payment changed after reservation");
            require(s,org,role);
            if(!p.payment().equals(journal.approved(s,org,external,role,coverage))) throw new IllegalStateException("Cashup approval changed before dispatch");
            JsonNode response=transport.postInvoice(XeroAccountingEndpoint.resolve(null,"Payments"),token,org,p.payload(),identity(s));
            String id=RecurringXeroPostingRules.canonicalUuid(one(response,"Payments").path("PaymentID").asText(null));
            RecurringXeroPaymentReadback.verify(one(accounting.get("Payments/"+id,token,org),"Payments"),p.payload(),id,external,p.account(),p.code());
            verifyInvoice(s,org,external,token,p.payment().amount(),true,id);require(s,org,role);
            journal.confirm(s,org,external,role,coverage,p.payment(),reserved,id,operator);
        }catch(Exception failure){journal.uncertain(s,p.hash(),operator);}
        return state(s,org,external);
    }
}
