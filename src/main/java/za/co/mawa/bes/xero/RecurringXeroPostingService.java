package za.co.mawa.bes.xero;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.service.UserAccessService;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Dedicated interactive test-only path. Ordinary queue and recurring source guards remain unchanged. */
@Service
public class RecurringXeroPostingService {
    private final RecurringXeroPostingJournal journal;
    private final XeroAccountingConfigurationService accounting;
    private final XeroIntegrationSettingsService settings;
    private final XeroAuthService auth;
    private final XeroInvoicePushService transport;
    private final UserAccessService access;
    private final ObjectMapper json;
    @Value("${mawa.recurring-billing.retail-xero-test-enabled:false}") private boolean enabled;
    @Value("${mawa.recurring-billing.retail-xero-test-pairs:}") private String pairs;
    @Value("${spring.profiles.active:}") private String profile;

    public RecurringXeroPostingService(RecurringXeroPostingJournal journal, XeroAccountingConfigurationService accounting,
            XeroIntegrationSettingsService settings, XeroAuthService auth, XeroInvoicePushService transport,
            UserAccessService access, ObjectMapper json) {
        this.journal=journal;this.accounting=accounting;this.settings=settings;this.auth=auth;
        this.transport=transport;this.access=access;this.json=json;
    }

    private record Prepared(RecurringXeroPostingJournal.Snapshot snapshot, String organisation,
                            XeroAccountingMapping mapping, ObjectNode payload, String hash, String key) { }

    /** No Xero financial write. Token refresh may rotate the existing OAuth credentials. */
    public Map<String,Object> preview(RecurringXeroPostingJournal.Selection selection, Consumer<LocalDate> coverage) throws IOException {
        String org=authoriseEnvironment(selection);
        var entry=journal.entry(selection);
        if(entry!=null) return state(selection,entry,org);
        Prepared p=prepare(selection,org,coverage);
        var result=new LinkedHashMap<String,Object>();
        result.put("status","PREVIEW_ONLY");result.put("invoiceId",selection.invoiceId());
        result.put("invoiceNumber",p.snapshot().invoiceNo());result.put("organisationId",org);
        result.put("accountCode",p.mapping().invoiceAccountCode());result.put("accountId",p.mapping().invoiceAccountId());
        result.put("taxType",p.mapping().invoiceTaxType());result.put("vatRatePercent",p.snapshot().rate());
        result.put("contactId",p.snapshot().contactId());result.put("partnerNumber",p.snapshot().partnerNumber());
        result.put("description",p.snapshot().description());
        result.put("netCents",p.snapshot().net());result.put("taxCents",p.snapshot().tax());result.put("totalCents",p.snapshot().total());
        result.put("invoiceDate",p.snapshot().date());result.put("dueDate",p.snapshot().due());
        result.put("periodStart",p.snapshot().start());result.put("periodEnd",p.snapshot().end());
        result.put("approvalHash",p.hash());result.put("xeroStatus","AUTHORISED");
        result.put("currency","ZAR");result.put("lineAmountTypes","Exclusive");result.put("testOnly",true);
        return result;
    }

    public Map<String,Object> submit(RecurringXeroPostingJournal.Selection selection, String approvedHash,
            String evidence, Consumer<LocalDate> coverage) throws IOException {
        String org=authoriseEnvironment(selection);
        if(approvedHash==null||!approvedHash.matches("[a-f0-9]{64}")||evidence==null||evidence.isBlank()||evidence.trim().length()>255)
            throw new IllegalArgumentException("Reviewed preview fingerprint and posting evidence are required");
        String operator=operator();
        var existing=journal.entry(selection);
        if(existing!=null) return state(selection,existing,org); // Never replay, even after a crash.
        Prepared p=prepare(selection,org,coverage);
        if(operator.equalsIgnoreCase(p.snapshot().creator())||operator.equalsIgnoreCase(p.snapshot().issuer()))
            throw new org.springframework.security.access.AccessDeniedException("External posting requires an independent operator");
        if(!p.hash().equals(approvedHash)) throw new IllegalStateException("Invoice or accounting mapping changed; preview and approve again");
        // Refresh before the reservation, then recheck the selected organisation and mapping.
        String token=auth.refreshAccessToken(selection.tenant());
        coverage.accept(p.snapshot().start());
        checkCurrent(selection,p);
        journal.reserve(p.snapshot(),org,p.mapping().invoiceAccountId(),p.mapping().invoiceTaxType(),p.hash(),p.key(),
                p.payload().toString(),operator,evidence.trim());
        // All code paths from here must retain the reservation. Do not retry an uncertain create.
        try {
            checkCurrent(selection,p);
            coverage.accept(p.snapshot().start());
            checkCurrent(selection,p);
            JsonNode response=transport.postInvoice(XeroAccountingEndpoint.resolve(null,"Invoices"),token,org,p.payload(),operationIdentity(selection));
            JsonNode candidate=one(response,"Invoices");
            String externalId=RecurringXeroPostingRules.canonicalUuid(candidate.path("InvoiceID").asText(null));
            JsonNode readback=one(accounting.get("Invoices/"+externalId,token,org),"Invoices");
            RecurringXeroReadback.verify(p.snapshot(),p.payload(),readback,externalId);
            coverage.accept(p.snapshot().start());
            if(!org.equals(authoriseEnvironment(selection))) throw new IllegalStateException("Xero organisation changed");
            var record=journal.entry(selection);
            if(record==null||!record.approvalHash().equals(p.hash())) throw new IllegalStateException("Posting journal unavailable");
            if("POSTED".equals(record.status())) return state(selection,record,org);
            journal.confirm(p.snapshot(),record,externalId,operator);
            return state(selection,journal.entry(selection),org);
        } catch(Exception failure) {
            // Do not surface raw Xero error bodies or tokens. A failed DB update still leaves a RESERVED row.
            journal.uncertain(selection,p.hash());
            var record=journal.entry(selection);
            if(record!=null) return state(selection,record,org);
            throw new IllegalStateException("External posting outcome requires reconciliation; do not retry creation");
        }
    }

    /** Read-back recovery only; absent/mismatched remote invoice never releases or replays the reservation. */
    public Map<String,Object> reconcile(RecurringXeroPostingJournal.Selection selection, Consumer<LocalDate> coverage) throws IOException {
        String org=authoriseEnvironment(selection);
        var record=journal.entry(selection);
        if(record==null) throw new IllegalStateException("No external creation reservation exists");
        if(!org.equals(record.organisation())) throw new IllegalStateException("Reserved invoice belongs to another Xero organisation");
        if("POSTED".equals(record.status())) return state(selection,record,org);
        if(!"RESERVED".equals(record.status())&&!"RECONCILIATION_REQUIRED".equals(record.status()))
            throw new IllegalStateException("Unknown posting journal status");
        var snap=journal.snapshot(selection);
        if(!snap.hash().equals(record.snapshotHash())||!snap.contactId().equals(record.contactId()))
            throw new IllegalStateException("Local issued invoice changed; manual review required");
        coverage.accept(snap.start());
        JsonNode stored=json.readTree(record.payload());
        if(!(stored instanceof ObjectNode payload)||!fingerprint(snap,org,record.accountId(),record.taxType(),record.payload()).equals(record.approvalHash())
                ||!XeroInvoicePushService.operationIdempotencyKey(org,operationIdentity(selection)).equals(record.requestKey()))
            throw new IllegalStateException("Reserved accounting payload failed integrity validation");
        String token=auth.refreshAccessToken(selection.tenant());
        if(!org.equals(authoriseEnvironment(selection))) throw new IllegalStateException("Xero organisation changed");
        JsonNode matches=lookupByNumber(snap.invoiceNo(),token,org);
        if(matches.size()!=1) return unresolved(selection,record,org,"NO_UNIQUE_EXTERNAL_INVOICE");
        try {
            String externalId=RecurringXeroPostingRules.canonicalUuid(matches.get(0).path("InvoiceID").asText(null));
            JsonNode remote=one(accounting.get("Invoices/"+externalId,token,org),"Invoices");
            RecurringXeroReadback.verify(snap,payload,remote,externalId);
            coverage.accept(snap.start());
            if(!org.equals(authoriseEnvironment(selection))) throw new IllegalStateException("Xero organisation changed");
            journal.confirm(snap,record,externalId,operator());
            return state(selection,journal.entry(selection),org);
        } catch(IllegalArgumentException|IllegalStateException mismatch) {
            return unresolved(selection,record,org,"READBACK_OR_LOCAL_STATE_MISMATCH");
        }
    }

    public Map<String,Object> status(RecurringXeroPostingJournal.Selection selection) {
        String org=authoriseEnvironment(selection);
        var record=journal.entry(selection);
        return record==null?Map.of("status","NOT_RESERVED","invoiceId",selection.invoiceId(),"testOnly",true):state(selection,record,org);
    }

    private Prepared prepare(RecurringXeroPostingJournal.Selection s,String org,Consumer<LocalDate> coverage)throws IOException {
        var snap=journal.snapshot(s);
        coverage.accept(snap.start());
        if(!settings.isInvoiceIntegrationEnabled()) throw new IllegalStateException("Existing Xero invoice integration must be enabled in the isolated test tenant");
        XeroAccountingMapping mapping=settings.accountingMapping();
        if(mapping==null||!mapping.matchesOrganisation(org)) throw new IllegalStateException("Save organisation-bound Xero accounting configuration first");
        var options=accounting.loadOptions(); // Fresh live GETs, not cached dispatch validation.
        if(!org.equals(RecurringXeroPostingRules.canonicalUuid(options.organisationId()))||!XeroAccountingConfigurationService.mappingValid(options,mapping))
            throw new IllegalStateException("Live Xero accounting mapping is invalid");
        var account=options.invoiceAccounts().stream().filter(a->a.accountId().equals(mapping.invoiceAccountId())&&a.code().equals(mapping.invoiceAccountCode())).findFirst().orElseThrow();
        var tax=options.taxRates().stream().filter(t->t.taxType().equals(mapping.invoiceTaxType())).findFirst().orElseThrow();
        if(!account.taxType().equals(tax.taxType())||tax.displayRate()==null||tax.displayRate().compareTo(snap.rate())!=0||tax.displayRate().signum()<=0)
            throw new IllegalStateException("Live revenue account tax type and rate must match the approved standard VAT snapshot");
        RecurringXeroPostingRules.canonicalUuid(mapping.invoiceAccountId());
        String token=auth.refreshAccessToken(s.tenant());
        if(!org.equals(authoriseEnvironment(s))) throw new IllegalStateException("Xero organisation changed");
        JsonNode contact=one(accounting.get("Contacts/"+snap.contactId(),token,org),"Contacts");
        if(!snap.contactId().equals(RecurringXeroPostingRules.canonicalUuid(contact.path("ContactID").asText(null)))
                ||!"ACTIVE".equals(contact.path("ContactStatus").asText())||!snap.partnerNumber().equals(contact.path("ContactNumber").asText()))
            throw new IllegalStateException("Live Xero contact does not match the reviewed local customer number");
        if(!lookupByNumber(snap.invoiceNo(),token,org).isEmpty()) throw new IllegalStateException("Invoice number already exists in Xero; do not create another invoice");
        ObjectNode payload=payload(snap,mapping);
        Prepared p=new Prepared(snap,org,mapping,payload,fingerprint(snap,org,mapping.invoiceAccountId(),mapping.invoiceTaxType(),payload.toString()),
                XeroInvoicePushService.operationIdempotencyKey(org,operationIdentity(s)));
        checkCurrent(s,p);
        return p;
    }

    private void checkCurrent(RecurringXeroPostingJournal.Selection s,Prepared p) {
        if(!p.organisation().equals(authoriseEnvironment(s))||!settings.isInvoiceIntegrationEnabled()||!p.mapping().equals(settings.accountingMapping()))
            throw new IllegalStateException("Xero integration or accounting mapping changed");
    }

    /** Local eligibility hint for the agreement screen; actual endpoints revalidate everything. */
    public boolean available() {
        if(!enabled||!("local".equals(profile)||"dev".equals(profile))) return false;
        String tenant=TenantContext.getCurrentTenant();
        if(tenant==null||tenant.isBlank()) return false;
        try { return RecurringXeroPostingRules.allowed(enabled,profile,pairs,tenant,
                auth.getXeroProperty(tenant,XeroUtils.XERO_TENANT_ID)); }
        catch(RuntimeException unavailable) { return false; }
    }

    private String authoriseEnvironment(RecurringXeroPostingJournal.Selection s) {
        if(s==null||s.period()<0||s.period()>1200||s.invoiceId()==null||s.invoiceId().isBlank()||s.invoiceId().length()>36
                ||s.tenant()==null||!s.tenant().equals(TenantContext.getCurrentTenant())) throw new IllegalArgumentException("Invalid tenant invoice selection");
        if(!enabled||!("local".equals(profile)||"dev".equals(profile))||UserContext.isPlatformSession()||UserContext.isBackgroundSession()
                ||UserContext.getHandoffId()!=null||UserContext.getSupportGrantId()!=null||UserContext.isExternalTransactionsBlocked())
            throw new org.springframework.security.access.AccessDeniedException("Recurring Xero posting is limited to isolated test sessions");
        operator();
        access.assertExternalTransactionAllowed("RECURRING-XERO-TEST");
        String org=auth.getXeroProperty(s.tenant(),XeroUtils.XERO_TENANT_ID);
        if(!RecurringXeroPostingRules.allowed(enabled,profile,pairs,s.tenant(),org))
            throw new org.springframework.security.access.AccessDeniedException("No exact authorised test tenant and Xero organisation pair");
        return RecurringXeroPostingRules.canonicalUuid(org);
    }
    private String operator() {
        String operator=UserContext.getCurrentUserId();
        if(operator==null||operator.isBlank()||operator.length()>255) throw new org.springframework.security.access.AccessDeniedException("Authenticated employee required");
        return operator;
    }

    private ObjectNode payload(RecurringXeroPostingJournal.Snapshot s,XeroAccountingMapping mapping) {
        ObjectNode root=json.createObjectNode();ObjectNode invoice=root.putArray("Invoices").addObject();
        invoice.put("Type","ACCREC");invoice.put("InvoiceNumber",s.invoiceNo());
        invoice.putObject("Contact").put("ContactID",s.contactId());
        invoice.put("Date",s.date().toString());invoice.put("DueDate",s.due().toString());
        invoice.put("Reference","MAWA-RB-"+s.selection().invoiceId());invoice.put("Status","AUTHORISED");
        invoice.put("CurrencyCode","ZAR");invoice.put("LineAmountTypes","Exclusive");
        ObjectNode line=invoice.putArray("LineItems").addObject();
        line.put("Description",s.description());line.put("Quantity",1);line.put("UnitAmount",BigDecimal.valueOf(s.net(),2));
        line.put("AccountCode",mapping.invoiceAccountCode());line.put("TaxType",mapping.invoiceTaxType());
        // No ItemCode or master-data writes: Xero item defaults must not override this approved line.
        return root;
    }
    private static String fingerprint(RecurringXeroPostingJournal.Snapshot s,String org,String account,String tax,String payload) {
        return RecurringXeroPostingRules.fingerprint(s.hash(),org,account,tax,payload);
    }
    private static String operationIdentity(RecurringXeroPostingJournal.Selection s) {
        return "recurring-invoice-create:"+s.tenant()+":"+s.invoiceId();
    }
    private JsonNode lookupByNumber(String number,String token,String org)throws IOException {
        JsonNode result=accounting.get("Invoices?InvoiceNumbers="+URLEncoder.encode(number,StandardCharsets.UTF_8),token,org).path("Invoices");
        if(!result.isArray()) throw new IOException("Unexpected Xero invoice lookup response");
        return result;
    }
    private static JsonNode one(JsonNode response,String key) {
        JsonNode array=response==null?null:response.path(key);
        if(array==null||!array.isArray()||array.size()!=1||!array.get(0).isObject()) throw new IllegalStateException("Expected exactly one Xero "+key+" record");
        return array.get(0);
    }
    private Map<String,Object> unresolved(RecurringXeroPostingJournal.Selection s,RecurringXeroPostingJournal.Entry record,String org,String reason){
        journal.recordCheck(s, record.approvalHash(), operator(), reason);
        Map<String,Object> result=new LinkedHashMap<>(state(s,journal.entry(s),org));
        if(!"POSTED".equals(result.get("status"))) result.put("reconciliationResult",reason);
        return result;
    }
    private Map<String,Object> state(RecurringXeroPostingJournal.Selection s,RecurringXeroPostingJournal.Entry entry,String org){
        if(entry==null||!org.equals(entry.organisation())) throw new IllegalStateException("Posting journal or organisation mismatch");
        Map<String,Object> result=new LinkedHashMap<>();result.put("invoiceId",s.invoiceId());result.put("organisationId",org);
        result.put("status",entry.status());result.put("xeroInvoiceId",entry.externalId());result.put("outcome",entry.outcome());
        result.put("testOnly",true);result.put("creationRetryAllowed",false);return result;
    }
}
