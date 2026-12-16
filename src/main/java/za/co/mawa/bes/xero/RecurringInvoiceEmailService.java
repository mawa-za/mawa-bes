package za.co.mawa.bes.xero;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.security.access.AccessDeniedException;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.service.QueuedOutgoingEmailService;
import za.co.mawa.bes.service.SharedOutgoingEmailService;
import java.time.LocalDate;
import java.util.Map;
import java.util.function.Consumer;

/** Explicit test-sink distribution only. Ordinary recurring email/payment guards remain intact. */
@Service
public class RecurringInvoiceEmailService {
    private final RecurringXeroPostingService xero;
    private final RecurringXeroPostingJournal journal;
    private final RecurringInvoiceEmailOutbox outbox;
    private final QueuedOutgoingEmailService queue;
    @Value("${mawa.recurring-billing.retail-email-test-enabled:false}") private boolean enabled;
    @Value("${mawa.outgoing.queue.enabled:false}") private boolean queueEnabled;
    @Value("${mawa.outgoing.invoice.enabled:false}") private boolean invoiceEnabled;
    @Value("${spring.profiles.active:}") private String profile;
    @Value("${mawa.recurring-billing.retail-email-test-tenant:}") private String testTenant;
    @Value("${mawa.recurring-billing.retail-email-test-recipient:}") private String testRecipient;

    public RecurringInvoiceEmailService(RecurringXeroPostingService xero, RecurringXeroPostingJournal journal,
                                        RecurringInvoiceEmailOutbox outbox, QueuedOutgoingEmailService queue) {
        this.xero=xero; this.journal=journal; this.outbox=outbox; this.queue=queue;
    }
    public boolean available() {
        if (!RecurringInvoiceEmailRules.allowed(enabled,queueEnabled,invoiceEnabled,profile,testTenant,TenantContext.getCurrentTenant())) return false;
        try { SharedOutgoingEmailService.validatedSingleAddress(testRecipient); return xero.available(); }
        catch (RuntimeException ex) { return false; }
    }
    private record Prepared(RecurringXeroPostingJournal.Posted posted, String recipient, String hash) { }
    private Prepared prepare(RecurringXeroPostingJournal.Selection selection, Consumer<LocalDate> coverage) {
        if (!available() || !selection.tenant().equals(TenantContext.getCurrentTenant()))
            throw new AccessDeniedException("Test invoice email is disabled for this tenant");
        var state=xero.status(selection); // rechecks environment, organisation, session and external access
        if (!"POSTED".equals(state.get("status"))) throw new IllegalStateException("Confirmed Xero posting required");
        var posted=journal.postedSnapshot(selection);
        var snapshot=posted.snapshot();
        var entry=posted.entry();
        if (!entry.externalId().equals(state.get("xeroInvoiceId"))
                || !entry.organisation().equals(state.get("organisationId")) || !entry.snapshotHash().equals(snapshot.hash()))
            throw new IllegalStateException("Posting confirmation changed");
        coverage.accept(snapshot.start());
        String recipient=SharedOutgoingEmailService.validatedSingleAddress(testRecipient);
        return new Prepared(posted,recipient,RecurringInvoiceEmailOutbox.hash(posted,recipient));
    }
    public Map<String,Object> preview(RecurringXeroPostingJournal.Selection selection, Consumer<LocalDate> coverage) {
        Prepared p=prepare(selection,coverage);
        var existing=outbox.existing(selection);
        if(existing!=null) return result(selection,existing);
        return Map.of("invoiceId",selection.invoiceId(),"status","EMAIL_PREVIEW_ONLY","testOnly",true,
                "recipient",p.recipient(),"invoiceNumber",p.posted().snapshot().invoiceNo(),"totalCents",p.posted().snapshot().total(),"emailApprovalHash",p.hash());
    }
    public Map<String,Object> submit(RecurringXeroPostingJournal.Selection selection, String approvedHash, Consumer<LocalDate> coverage) {
        Prepared p=prepare(selection,coverage);
        var existing=outbox.existing(selection);
        if(existing!=null) return result(selection,existing);
        if (!p.hash().equals(approvedHash)) throw new IllegalArgumentException("Review the current test email preview first");
        // Local transaction locks and rechecks the approved posted snapshot. No external send here.
        var authorisation=outbox.enqueue(selection,p.posted(),p.recipient(),p.hash());
        return result(selection,authorisation);
    }
    public Map<String,Object> status(RecurringXeroPostingJournal.Selection selection, Consumer<LocalDate> coverage) {
        prepare(selection,coverage);
        var existing=outbox.existing(selection);
        return existing==null ? Map.of("invoiceId",selection.invoiceId(),"testOnly",true,"status","EMAIL_NOT_QUEUED") : result(selection,existing);
    }
    private Map<String,Object> result(RecurringXeroPostingJournal.Selection selection,RecurringInvoiceEmailOutbox.Authorisation auth) {
        var state=queue.sourceStatus(RecurringInvoiceEmailOutbox.SOURCE,selection.invoiceId(),auth.requestId())
                .orElseThrow(()->new IllegalStateException("Test email request not found"));
        return Map.of("invoiceId",selection.invoiceId(),"testOnly",true,"status","EMAIL_OUTBOX","requestId",state.requestId(),
                "recipient",auth.recipient(),"mailStatus",state.status(),"attempts",state.attempts());
    }
}
