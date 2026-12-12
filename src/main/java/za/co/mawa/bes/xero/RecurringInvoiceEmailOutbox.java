package za.co.mawa.bes.xero;

import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.HtmlUtils;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.dto.File;
import za.co.mawa.bes.service.InvoiceService;
import za.co.mawa.bes.service.QueuedOutgoingEmailService;
import za.co.mawa.bes.service.SharedOutgoingEmailService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Base64;
import java.util.List;
import java.util.Objects;

/** A local transaction only: authorisation + immutable MIME + outbox row. Never contacts Microsoft 365. */
@Service
public class RecurringInvoiceEmailOutbox {
    static final String SOURCE="recurring-invoice-test";
    static final String EVENT="initial-test-distribution-v1";
    private final EntityManager entityManager;
    private final RecurringXeroPostingJournal journal;
    private final InvoiceService invoices;
    private final QueuedOutgoingEmailService queue;

    public RecurringInvoiceEmailOutbox(EntityManager entityManager,RecurringXeroPostingJournal journal,
                                       InvoiceService invoices,QueuedOutgoingEmailService queue) {
        this.entityManager=entityManager;this.journal=journal;this.invoices=invoices;this.queue=queue;
    }
    record Authorisation(String requestId,String recipient,String approvalHash) { }
    @Transactional(readOnly=true)
    public Authorisation existing(RecurringXeroPostingJournal.Selection selection) {
        return entityManager.unwrap(Session.class).doReturningWork(c -> {
            validateConnection(c,selection);
            return find(c,selection);
        });
    }

    @Transactional
    public Authorisation enqueue(RecurringXeroPostingJournal.Selection selection,RecurringXeroPostingJournal.Posted expected,
                                 String recipient,String approvedHash) {
        String operator=UserContext.getCurrentUserId();
        if (operator==null || operator.isBlank() || operator.length()>255) throw new SecurityException("Authenticated employee required");
        recipient=SharedOutgoingEmailService.validatedSingleAddress(recipient);
        final String destination=recipient;
        final Session session=entityManager.unwrap(Session.class);
        // Lock and revalidate the financial snapshot in the same physical tenant connection used by the outbox.
        String connectionId=session.doReturningWork(c -> {
            String id=validateConnection(c,selection);
            var posted=journal.postedSnapshotInTransaction(c,selection);
            if (!expected.equals(posted) || !approvedHash.equals(hash(posted,destination)))
                throw new IllegalStateException("Posted invoice or email approval changed");
            return id;
        });
        Authorisation existing=session.doReturningWork(c -> find(c,selection));
        if (existing!=null) return existing; // No replacement recipient, MIME or authorisation after the first enqueue.
        String number=expected.snapshot().invoiceNo();
        byte[] pdf=invoices.generateRecurringTestInvoicePdf(selection.invoiceId()).toByteArray();
        if (pdf.length==0 || pdf.length>7*1024*1024) throw new IllegalStateException("Invoice PDF missing or too large");
        File file=new File();file.setName("TEST_invoice_"+number.replaceAll("[^A-Za-z0-9_-]","_"));
        file.setType("pdf");file.setContent(Base64.getEncoder().encodeToString(pdf));
        // No orphaned prior message may be silently adopted as a new authorised send.
        session.doWork(c -> {
            if (!connectionId.equals(validateConnection(c,selection))) throw new IllegalStateException("Tenant transaction changed");
            try (PreparedStatement ps=c.prepareStatement("SELECT id FROM outbound_email_message WHERE source=? AND resource_id=? FOR UPDATE")) {
                ps.setString(1,SOURCE);ps.setString(2,selection.invoiceId());
                try (var rs=ps.executeQuery()) {if(rs.next()) throw new IllegalStateException("Unlinked test email requires investigation");}
            }
        });
        String requestId=queue.queueWithStableKey(destination,"TEST ONLY - Invoice "+number,
                "<html><body><p>TEST ONLY. Do not pay. This is a MAWA recurring invoice distribution test.</p><p>Invoice "
                        +HtmlUtils.htmlEscape(number)+" attached.</p></body></html>",List.of(file),SOURCE,selection.invoiceId(),EVENT);
        return session.doReturningWork(c -> {
            if (!connectionId.equals(validateConnection(c,selection))) throw new IllegalStateException("Tenant transaction changed");
            try (PreparedStatement ps=c.prepareStatement("SELECT id FROM outbound_email_message WHERE id=? AND source=? AND resource_id=?")) {
                ps.setString(1,requestId);ps.setString(2,SOURCE);ps.setString(3,selection.invoiceId());
                try (var rs=ps.executeQuery()) {if(!rs.next()) throw new IllegalStateException("Outbox is not visible in the tenant transaction");}
            }
            try (PreparedStatement ps=c.prepareStatement("""
                INSERT INTO reseller_recurring_billing_email_test
                    (invoice_id,mail_request_id,revision_id,period_index,client_tenant_id,assignment_id,
                     xero_organisation_id,xero_invoice_id,snapshot_hash,email_approval_hash,recipient,authorised_by)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """)) {
                Object[] values={selection.invoiceId(),requestId,expected.snapshot().revision(),selection.period(),selection.client(),selection.assignment(),
                        expected.entry().organisation(),expected.entry().externalId(),expected.snapshot().hash(),approvedHash,destination,operator};
                for(int i=0;i<values.length;i++) ps.setObject(i+1,values[i]);
                if(ps.executeUpdate()!=1) throw new IllegalStateException("Email authorisation did not persist");
            }
            return new Authorisation(requestId,destination,approvedHash);
        });
    }
    /** Worker-side check after the lease is committed; reject an orphan, mismatched recipient or lost confirmation. */
    @Transactional(readOnly=true)
    public String dispatchOrganisation(String requestId,String leaseToken,String recipient) {
        String tenant=TenantContext.getCurrentTenant();
        if(tenant==null||tenant.isBlank()||requestId==null||leaseToken==null||recipient==null)
            throw new IllegalStateException("Test mail lease context required");
        return entityManager.unwrap(Session.class).doReturningWork(c -> {
            try(var stmt=c.createStatement();var rs=stmt.executeQuery("SELECT DATABASE()")) {
                if(!rs.next()||!tenant.equals(rs.getString(1))) throw new IllegalStateException("Incorrect test mail schema");
            }
            try(var ps=c.prepareStatement("""
                SELECT a.xero_organisation_id FROM reseller_recurring_billing_email_test a
                JOIN outbound_email_message m ON m.id=a.mail_request_id AND m.resource_id=a.invoice_id
                JOIN reseller_recurring_billing_xero_post x ON x.invoice_id=a.invoice_id
                  AND x.revision_id=a.revision_id AND x.period_index=a.period_index AND x.client_tenant_id=a.client_tenant_id
                  AND x.assignment_id=a.assignment_id AND x.xero_organisation_id=a.xero_organisation_id
                  AND x.xero_invoice_id=a.xero_invoice_id AND x.snapshot_hash=a.snapshot_hash
                JOIN invoice i ON i.id=a.invoice_id AND i.xero_invoice_id=a.xero_invoice_id
                WHERE m.id=? AND m.source=? AND m.state='PROCESSING' AND m.lease_token=? AND m.attempt_count=1
                  AND m.lease_until>UTC_TIMESTAMP(6)
                  AND BINARY a.recipient=BINARY ? AND x.status='POSTED' AND x.last_outcome='EXACT_READBACK_MATCH'
                  AND i.source_type='RESELLER_RECURRING' AND i.status='ISSUED' AND i.integration_status='POSTED'
                  AND i.subtotal_cents=x.net_cents AND i.tax_cents=x.tax_cents AND i.total_cents=x.total_cents
                """)) {
                ps.setString(1,requestId);ps.setString(2,SOURCE);ps.setString(3,leaseToken);ps.setString(4,recipient);
                try(var rs=ps.executeQuery()) {
                    if(!rs.next()) throw new IllegalStateException("Test mail authorisation is no longer valid");
                    String org=rs.getString(1);
                    if(rs.next()) throw new IllegalStateException("Ambiguous test mail authorisation");
                    return org;
                }
            }
        });
    }

    static String hash(RecurringXeroPostingJournal.Posted posted,String recipient) {
        return RecurringInvoiceEmailRules.approvalHash(posted.snapshot().hash(),posted.entry().approvalHash(),posted.entry().externalId(),recipient);
    }
    private Authorisation find(Connection c,RecurringXeroPostingJournal.Selection selection)throws SQLException {
        try (PreparedStatement ps=c.prepareStatement("""
            SELECT a.mail_request_id,a.recipient,a.email_approval_hash,m.id
              FROM reseller_recurring_billing_email_test a
              LEFT JOIN outbound_email_message m ON m.id=a.mail_request_id AND m.source=? AND m.resource_id=a.invoice_id
             WHERE a.invoice_id=? AND a.client_tenant_id=? AND a.assignment_id=? AND a.period_index=?
            """)) {
            ps.setString(1,SOURCE);ps.setString(2,selection.invoiceId());ps.setString(3,selection.client());
            ps.setString(4,selection.assignment());ps.setInt(5,selection.period());
            try (var rs=ps.executeQuery()) {
                if(!rs.next()) return null;
                if(rs.getString(4)==null) throw new IllegalStateException("Linked test email is missing");
                return new Authorisation(rs.getString(1),rs.getString(2),rs.getString(3));
            }
        }
    }
    private String validateConnection(Connection c,RecurringXeroPostingJournal.Selection selection)throws SQLException {
        if(!Objects.equals(selection.tenant(),TenantContext.getCurrentTenant()) || selection.tenant()==null
                || !org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive() || c.getAutoCommit())
            throw new IllegalStateException("Tenant-bound email transaction required");
        try(var stmt=c.createStatement();var rs=stmt.executeQuery("SELECT DATABASE(), CONNECTION_ID()")) {
            if(!rs.next()||!selection.tenant().equals(rs.getString(1))) throw new IllegalStateException("Incorrect email tenant schema");
            return rs.getString(2);
        }
    }
}
