package za.co.mawa.bes.xero;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import za.co.mawa.bes.configuration.context.TenantContext;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/** All journal writes are committed before/after, never across, a remote HTTP request.
 * JDBC-only, single physical connection; reject an ambient Spring transaction or wrong schema. */
@Service
public class RecurringXeroPostingJournal {
    private final JdbcTemplate jdbc;
    public RecurringXeroPostingJournal(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Selection(String tenant, String client, String assignment, int period, String invoiceId) { }
    public record Snapshot(Selection selection, long revision, String invoiceNo, String sourceId,
                           String partnerId, String partnerNumber, String contactId, String productId,
                           String description, LocalDate start, LocalDate end, LocalDate date, LocalDate due,
                           long net, long tax, long total, BigDecimal rate, String creator, String issuer,
                           String vatPolicy) {
        String hash() {
            return RecurringXeroPostingRules.fingerprint(selection.tenant(), selection.client(), selection.assignment(),
                    Integer.toString(selection.period()), selection.invoiceId(), Long.toString(revision), invoiceNo,
                    sourceId, partnerId, partnerNumber, contactId, productId, description, start.toString(), end.toString(),
                    date.toString(), due.toString(), Long.toString(net), Long.toString(tax), Long.toString(total),
                    rate.stripTrailingZeros().toPlainString(), creator, issuer, vatPolicy);
        }
    }
    public record Entry(String organisation, String accountId, String taxType, String contactId, String snapshotHash,
                        String approvalHash, String requestKey, String payload, String status, String externalId,
                        String outcome) { }

    private static final String SNAPSHOT_SQL = """
        SELECT l.revision_id, i.invoice_no, i.source_id, i.partner_id, p.partner_number, pa.xero_contact_id,
               il.product_id, il.description, l.period_start, l.period_end, i.invoice_date, i.due_date,
               l.net_cents, l.tax_cents, l.total_cents, l.vat_rate_percent, i.created_by, l.local_issued_by, l.vat_policy_id
          FROM reseller_recurring_billing_period l
          JOIN reseller_recurring_billing_agreement a ON a.revision_id=l.revision_id
          JOIN reseller_recurring_billing_proposal p ON p.revision_id=a.revision_id AND p.assignment_id=a.assignment_id
            AND p.client_tenant_id=a.client_tenant_id
          JOIN reseller_recurring_billing_mapping_review r ON r.revision_id=a.revision_id AND r.partner_id=p.partner_id
            AND r.assignment_id=a.assignment_id AND r.client_tenant_id=a.client_tenant_id
          JOIN invoice i ON i.id=l.invoice_id
          JOIN invoice_line il ON il.invoice_id=i.id
          JOIN partner pa ON pa.id=p.partner_id
          JOIN product prod ON prod.id=r.product_id
         WHERE a.client_tenant_id=? AND a.assignment_id=? AND l.period_index=? AND i.id=?
           AND a.status='APPROVED_POSTING_DISABLED' AND a.tax_treatment='STANDARD' AND a.effective_from<=l.period_start
           AND l.status='LOCAL_ISSUED' AND l.local_issued_at IS NOT NULL AND l.local_issued_by IS NOT NULL
           AND l.actual_invoice_date=l.invoice_date AND l.actual_due_date=l.due_date
           AND i.invoice_date=l.actual_invoice_date AND i.due_date=l.actual_due_date
           AND i.source_type='RESELLER_RECURRING' AND i.status='ISSUED'
           AND i.xero_invoice_id IS NULL AND i.xero_invoice_no IS NULL AND i.integration_status IS NULL
           AND i.partner_id=p.partner_id AND pa.number=p.partner_number AND pa.xero_contact_id IS NOT NULL
           AND EXISTS (SELECT 1 FROM partner_view pv WHERE pv.partner_id=p.partner_id
               AND pv.partner_no=p.partner_number AND pv.partner_role='CUSTOMER')
           AND NOT EXISTS (SELECT 1 FROM partner other WHERE other.xero_contact_id=pa.xero_contact_id AND other.id<>pa.id)
           AND prod.available_for_sale=TRUE AND (prod.valid_from IS NULL OR prod.valid_from<=i.invoice_date)
           AND (prod.valid_to IS NULL OR prod.valid_to>=i.invoice_date)
           AND i.currency='ZAR' AND i.vat_pricing_method_snapshot='EXCLUSIVE' AND i.vat_registered_snapshot=TRUE
           AND i.subtotal_cents=l.net_cents AND i.tax_cents=l.tax_cents AND i.total_cents=l.total_cents
           AND i.balance_cents=l.total_cents AND i.paid_cents=0 AND i.credited_cents=0 AND i.discount_cents=0
           AND il.product_id=r.product_id AND il.description=p.description AND il.quantity=1 AND il.show_amount=TRUE
           AND il.unit_price_cents=l.net_cents AND il.subtotal_cents=l.net_cents AND il.tax_cents=l.tax_cents
           AND il.total_cents=l.total_cents AND il.discount_cents=0 AND il.vat_treatment_snapshot='STANDARD'
           AND l.tax_treatment='STANDARD' AND il.vat_rate_percent_snapshot=l.vat_rate_percent
           AND il.xero_tax_type_snapshot IS NULL
           AND (SELECT COUNT(*) FROM invoice_line all_lines WHERE all_lines.invoice_id=i.id)=1
           AND NOT EXISTS (SELECT 1 FROM invoice_payment ip WHERE ip.invoice_id=i.id)
           AND NOT EXISTS (SELECT 1 FROM credit_note cn WHERE cn.invoice_id=i.id)
           AND NOT EXISTS (SELECT 1 FROM message_queue mq WHERE mq.reference_id=i.id AND mq.message_type='XERO-INVOICE')
           AND NOT EXISTS (SELECT 1 FROM reseller_recurring_billing_proposal newer WHERE newer.client_tenant_id=p.client_tenant_id
                AND newer.assignment_id=p.assignment_id AND newer.revision_id>p.revision_id)
        """;

    public Snapshot snapshot(Selection selection) { return connection(selection, false, c -> snapshot(c, selection, false)); }

    /** Recheck the original immutable financial snapshot after confirmed Xero posting. */
    public record Posted(Snapshot snapshot, Entry entry) { }

    public Posted postedSnapshot(Selection selection) {
        return connection(selection, false, c -> {
            Entry before = entry(c, selection, false);
            Posted current = postedSnapshot(c, selection, false);
            if (!current.entry().equals(before)) throw new IllegalStateException("Confirmed invoice changed during read");
            return current;
        });
    }

    /** Local mail/payment capture uses the already-bound Hibernate connection. */
    public Posted postedSnapshotInTransaction(Connection c, Selection selection) throws SQLException {
        assertBoundTenant(c, selection);
        return postedSnapshot(c, selection, true);
    }

    /** Separate immutable-invoice verification after the locally journaled full payment.
     * This does not relax the unpaid guards on invoice posting, recipient review or email. */
    public Posted settledSnapshotInTransaction(Connection c, Selection selection) throws SQLException {
        assertBoundTenant(c, selection);
        return postedSnapshot(c, selection, true, true);
    }

    private void assertBoundTenant(Connection c, Selection selection) throws SQLException {
        if (!Objects.equals(selection.tenant(),TenantContext.getCurrentTenant()) || blank(selection.tenant())
                || !TransactionSynchronizationManager.isActualTransactionActive() || c.getAutoCommit())
            throw new IllegalStateException("Bound tenant transaction required for recurring financial operations");
        try (var stmt=c.createStatement(); var rs=stmt.executeQuery("SELECT DATABASE()")) {
            if (!rs.next() || !selection.tenant().equals(rs.getString(1))) throw new IllegalStateException("Incorrect tenant schema");
        }
    }

    private Posted postedSnapshot(Connection c, Selection selection, boolean lock) throws SQLException {
        return postedSnapshot(c, selection, lock, false);
    }

    private Posted postedSnapshot(Connection c, Selection selection, boolean lock, boolean settled) throws SQLException {
        // Same lock order as reserve/confirm: invoice and period, then journal.
        Snapshot current = snapshot(c, selection, lock, true, settled);
        Entry record = entry(c, selection, lock);
        if (record == null || !"POSTED".equals(record.status()) || blank(record.externalId())
                || !current.hash().equals(record.snapshotHash()))
            throw new IllegalStateException("Confirmed invoice snapshot changed");
        return new Posted(current,record);
    }

    private Snapshot snapshot(Connection c, Selection s, boolean lock) throws SQLException {
        return snapshot(c, s, lock, false);
    }

    private Snapshot snapshot(Connection c, Selection s, boolean lock, boolean posted) throws SQLException {
        return snapshot(c, s, lock, posted, false);
    }

    private Snapshot snapshot(Connection c, Selection s, boolean lock, boolean posted, boolean settled) throws SQLException {
        if (settled && !posted) throw new IllegalArgumentException("Confirmed invoice required");
        String sql = SNAPSHOT_SQL;
        if (posted) {
            sql = sql.replace("AND i.xero_invoice_id IS NULL AND i.xero_invoice_no IS NULL AND i.integration_status IS NULL",
                    """ 
                    AND i.integration_status='POSTED' AND EXISTS (
                        SELECT 1 FROM reseller_recurring_billing_xero_post x
                        WHERE x.invoice_id=i.id AND x.revision_id=l.revision_id AND x.period_index=l.period_index
                          AND x.client_tenant_id=a.client_tenant_id AND x.assignment_id=a.assignment_id
                          AND x.status='POSTED' AND x.last_outcome='EXACT_READBACK_MATCH'
                          AND x.xero_invoice_id=i.xero_invoice_id AND x.invoice_no=i.xero_invoice_no
                          AND x.contact_id=pa.xero_contact_id AND x.tax_type=il.xero_tax_type_snapshot
                          AND x.net_cents=l.net_cents AND x.tax_cents=l.tax_cents AND x.total_cents=l.total_cents)
                    """).replace("AND il.xero_tax_type_snapshot IS NULL", "AND il.xero_tax_type_snapshot IS NOT NULL");
        }
        if (settled) {
            sql = sql.replace("AND i.source_type='RESELLER_RECURRING' AND i.status='ISSUED'",
                              "AND i.source_type='RESELLER_RECURRING' AND i.status='PAID'")
                     .replace("AND i.balance_cents=l.total_cents AND i.paid_cents=0 AND i.credited_cents=0 AND i.discount_cents=0",
                              "AND i.balance_cents=0 AND i.paid_cents=l.total_cents AND i.credited_cents=0 AND i.discount_cents=0")
                     .replace("AND NOT EXISTS (SELECT 1 FROM invoice_payment ip WHERE ip.invoice_id=i.id)", """
                         AND (SELECT COUNT(*) FROM invoice_payment ip WHERE ip.invoice_id=i.id)=1
                         AND EXISTS (SELECT 1 FROM reseller_recurring_billing_payment_capture pc
                             JOIN invoice_payment ip ON ip.id=pc.invoice_payment_id AND ip.invoice_id=pc.invoice_id
                             WHERE pc.invoice_id=i.id AND pc.revision_id=l.revision_id AND pc.period_index=l.period_index
                               AND pc.client_tenant_id=a.client_tenant_id AND pc.assignment_id=a.assignment_id
                               AND pc.status='LOCAL_CAPTURED' AND pc.amount_cents=l.total_cents
                               AND pc.xero_invoice_id=i.xero_invoice_id AND ip.receipt_id=pc.receipt_id
                               AND ip.amount_cents=pc.amount_cents AND ip.status='POSTED' AND ip.payment_method='EFT'
                               AND DATE(ip.payment_date)=pc.payment_date AND (
                                   (ip.xero_payment_id IS NULL AND ip.xero_sync_status='NOT_POSTED') OR
                                   (ip.xero_payment_id IS NOT NULL AND ip.xero_sync_status='POSTED' AND EXISTS (
                                     SELECT 1 FROM reseller_recurring_billing_xero_payment xp
                                     WHERE xp.invoice_id=i.id AND xp.invoice_payment_id=ip.id AND xp.status='POSTED'
                                       AND xp.xero_payment_id=ip.xero_payment_id AND xp.organisation_id=pc.xero_organisation_id
                                       AND xp.xero_invoice_id=pc.xero_invoice_id))))
                         """);
        }
        try (PreparedStatement ps = c.prepareStatement(sql + (lock ? " FOR UPDATE" : ""))) {
            bind(ps, s.client(), s.assignment(), s.period(), s.invoiceId());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("Eligible same-day issued standard-VAT invoice and matching ledger required");
                var result = new Snapshot(s, rs.getLong("revision_id"), rs.getString("invoice_no"), rs.getString("source_id"),
                        rs.getString("partner_id"), rs.getString("partner_number"),
                        RecurringXeroPostingRules.canonicalUuid(rs.getString("xero_contact_id")), rs.getString("product_id"),
                        rs.getString("description"), rs.getObject("period_start", LocalDate.class), rs.getObject("period_end", LocalDate.class),
                        rs.getObject("invoice_date", LocalDate.class), rs.getObject("due_date", LocalDate.class),
                        rs.getLong("net_cents"), rs.getLong("tax_cents"), rs.getLong("total_cents"), rs.getBigDecimal("vat_rate_percent"),
                        rs.getString("created_by"), rs.getString("local_issued_by"), rs.getString("vat_policy_id"));
                if (rs.next()) throw new IllegalStateException("Ambiguous recurring invoice ledger");
                String source = UUID.nameUUIDFromBytes((result.revision()+":"+s.period()).getBytes(StandardCharsets.UTF_8)).toString();
                if (!source.equals(result.sourceId()) || blank(result.invoiceNo()) || result.invoiceNo().length()>255 || result.invoiceNo().contains(",") || result.invoiceNo().chars().anyMatch(Character::isISOControl)
                        || blank(result.creator()) || blank(result.issuer()) || blank(result.description()) || blank(result.vatPolicy())
                        || result.start()==null || result.end()==null || result.date()==null || result.due()==null
                        || result.end().isBefore(result.start()) || !result.end().plusDays(1).equals(result.date())
                        || result.due().isBefore(result.date()) || result.date().isAfter(LocalDate.now(java.time.ZoneId.of("Africa/Johannesburg"))))
                    throw new IllegalStateException("Recurring invoice snapshot is inconsistent");
                RecurringXeroPostingRules.verifyStandardAmounts(result.net(), result.tax(), result.total(), result.rate());
                return result;
            }
        }
    }

    public Entry entry(Selection s) { return connection(s, false, c -> entry(c, s, false)); }
    private Entry entry(Connection c, Selection s, boolean lock) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
            SELECT xero_organisation_id,account_id,tax_type,contact_id,snapshot_hash,approval_hash,request_key,payload_json,
                   status,xero_invoice_id,last_outcome
              FROM reseller_recurring_billing_xero_post
             WHERE invoice_id=? AND client_tenant_id=? AND assignment_id=? AND period_index=?
            """ + (lock ? " FOR UPDATE" : ""))) {
            bind(ps,s.invoiceId(),s.client(),s.assignment(),s.period());
            try (ResultSet rs=ps.executeQuery()) {
                return rs.next()?new Entry(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),
                        rs.getString(6),rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10),rs.getString(11)):null;
            }
        }
    }

    /** Committed reservation; a duplicate INSERT (including concurrent callers) cannot authorize another write. */
    public void reserve(Snapshot expected, String org, String account, String taxType, String approvalHash,
                        String key, String payload, String operator, String evidence) {
        Selection s=expected.selection();
        connection(s,true,c -> {
            Snapshot current=snapshot(c,s,true);
            if (!expected.equals(current) || entry(c,s,true)!=null) throw new IllegalStateException("Invoice changed or submission already reserved; use read-back reconciliation");
            try (PreparedStatement ps=c.prepareStatement("""
                INSERT INTO reseller_recurring_billing_xero_post
                  (invoice_id,revision_id,period_index,client_tenant_id,assignment_id,xero_organisation_id,invoice_no,
                   account_id,tax_type,contact_id,snapshot_hash,approval_hash,request_key,payload_json,net_cents,tax_cents,total_cents,
                   status,authorised_by,evidence_reference,last_outcome)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'RESERVED',?,?,'WRITE_NOT_CONFIRMED')
                """)) {
                bind(ps,s.invoiceId(),expected.revision(),s.period(),s.client(),s.assignment(),org,expected.invoiceNo(),
                        account,taxType,expected.contactId(),expected.hash(),approvalHash,key,payload,expected.net(),expected.tax(),
                        expected.total(),operator,evidence);
                if (ps.executeUpdate()!=1) throw new IllegalStateException("External posting reservation failed");
            }
            return null;
        });
    }

    public void uncertain(Selection s, String approvalHash) {
        connection(s,true,c -> {
            try (PreparedStatement ps=c.prepareStatement("""
                UPDATE reseller_recurring_billing_xero_post SET status='RECONCILIATION_REQUIRED',updated_at=CURRENT_TIMESTAMP,
                       last_outcome='WRITE_OR_READBACK_UNCERTAIN'
                 WHERE invoice_id=? AND client_tenant_id=? AND assignment_id=? AND period_index=? AND approval_hash=? AND status='RESERVED'
                """)) {
                bind(ps,s.invoiceId(),s.client(),s.assignment(),s.period(),approvalHash); ps.executeUpdate();
            }
            return null;
        });
    }

    public void recordCheck(Selection s, String hash, String operator, String outcome) {
        if(!"NO_UNIQUE_EXTERNAL_INVOICE".equals(outcome) && !"READBACK_OR_LOCAL_STATE_MISMATCH".equals(outcome))
            throw new IllegalArgumentException("Unknown reconciliation outcome");
        connection(s,true,c -> {
            try(PreparedStatement ps=c.prepareStatement("""
                UPDATE reseller_recurring_billing_xero_post SET status='RECONCILIATION_REQUIRED',last_outcome=?,
                       last_checked_by=?,last_checked_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP
                 WHERE invoice_id=? AND client_tenant_id=? AND assignment_id=? AND period_index=? AND approval_hash=?
                   AND status IN ('RESERVED','RECONCILIATION_REQUIRED')
                """)) {
                bind(ps,outcome,operator,s.invoiceId(),s.client(),s.assignment(),s.period(),hash); ps.executeUpdate();
            }
            return null;
        });
    }

    /** Link only a fully verified remote invoice. Invoice and journal updates are atomic. */
    public void confirm(Snapshot expected, Entry expectedEntry, String externalId, String operator) {
        Selection s=expected.selection();
        connection(s,true,c -> {
            // Lock in the same order as reserve: invoice/period, then journal. A previously confirmed
            // result can be returned idempotently by the caller; a concurrent confirmation may fail closed.
            Snapshot current=snapshot(c,s,true);
            Entry record=entry(c,s,true);
            if (!expected.equals(current) || record==null || !record.approvalHash().equals(expectedEntry.approvalHash())
                    || !record.snapshotHash().equals(expected.hash()) || !("RESERVED".equals(record.status()) || "RECONCILIATION_REQUIRED".equals(record.status())))
                throw new IllegalStateException("Local or authorised posting snapshot changed; reconciliation required");
            try (PreparedStatement ps=c.prepareStatement("""
                SELECT COUNT(*) FROM invoice WHERE xero_invoice_id=? AND id<>?
                """)) {
                bind(ps,externalId,s.invoiceId());
                try (ResultSet rs=ps.executeQuery()) { if (!rs.next() || rs.getInt(1)!=0) throw new IllegalStateException("Xero ID already linked to another local invoice"); }
            }
            try (PreparedStatement ps=c.prepareStatement("""
                UPDATE invoice_line SET xero_tax_type_snapshot=? WHERE invoice_id=? AND xero_tax_type_snapshot IS NULL
                """)) {
                bind(ps,record.taxType(),s.invoiceId());
                if(ps.executeUpdate()!=1) throw new IllegalStateException("Invoice line Xero tax snapshot update failed");
            }
            try (PreparedStatement ps=c.prepareStatement("""
                UPDATE invoice SET xero_invoice_id=?,xero_invoice_no=?,integration_status='POSTED',integration_error=NULL,
                       integration_posted_at=CURRENT_TIMESTAMP,integration_last_attempt_at=CURRENT_TIMESTAMP
                 WHERE id=? AND source_type='RESELLER_RECURRING' AND status='ISSUED' AND xero_invoice_id IS NULL AND integration_status IS NULL
                """)) {
                bind(ps,externalId,expected.invoiceNo(),s.invoiceId());
                if(ps.executeUpdate()!=1) throw new IllegalStateException("Invoice link failed");
            }
            try (PreparedStatement ps=c.prepareStatement("""
                UPDATE reseller_recurring_billing_xero_post SET status='POSTED',xero_invoice_id=?,confirmed_by=?,
                       confirmed_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP,last_outcome='EXACT_READBACK_MATCH'
                 WHERE invoice_id=? AND approval_hash=? AND status IN ('RESERVED','RECONCILIATION_REQUIRED')
                """)) {
                bind(ps,externalId,operator,s.invoiceId(),expectedEntry.approvalHash());
                if(ps.executeUpdate()!=1) throw new IllegalStateException("Posting journal confirmation failed");
            }
            return null;
        });
    }

    @FunctionalInterface private interface SqlWork<T> { T run(Connection c) throws SQLException; }
    private <T> T connection(Selection s, boolean write, SqlWork<T> work) {
        if (!Objects.equals(s.tenant(),TenantContext.getCurrentTenant()) || blank(s.tenant())
                || TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isSynchronizationActive())
            throw new IllegalStateException("Dedicated tenant JDBC connection without ambient transaction required");
        return jdbc.execute((ConnectionCallback<T>) c -> {
            if (!c.getAutoCommit()) throw new IllegalStateException("Unexpected existing JDBC transaction");
            try(var stmt=c.createStatement();var rs=stmt.executeQuery("SELECT DATABASE()")) {
                if(!rs.next()||!s.tenant().equals(rs.getString(1))) throw new IllegalStateException("Incorrect tenant schema");
            }
            if(!write) return work.run(c);
            c.setAutoCommit(false);
            boolean completed=false;
            try {
                T result=work.run(c);c.commit();completed=true;return result;
            } catch(SQLException|RuntimeException|Error failure) {
                try { c.rollback();completed=true; } catch(SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
                throw failure;
            } finally {
                // Do not switch to autocommit if rollback itself failed (pool must discard/reset).
                if(completed) c.setAutoCommit(true);
            }
        });
    }
    private static void bind(PreparedStatement ps,Object... values)throws SQLException {
        for(int i=0;i<values.length;i++) ps.setObject(i+1,values[i]);
    }
    private static boolean blank(String s){return s==null||s.isBlank();}
}
