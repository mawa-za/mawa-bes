package za.co.mawa.bes.xero;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import za.co.mawa.bes.configuration.context.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import za.co.mawa.bes.service.v2.RecurringPaymentCaptureService;
import java.time.LocalDate;
import java.util.Objects;
import java.util.List;
import java.util.function.Consumer;

/** The remote request is never made in this transaction. */
@Service
public class RecurringXeroPaymentJournal {
    private final JdbcTemplate jdbc;
    private final RecurringPaymentCaptureService capture;
    public RecurringXeroPaymentJournal(JdbcTemplate jdbc, RecurringPaymentCaptureService capture) {
        this.jdbc=jdbc; this.capture=capture;
    }
    public record Payment(String invoiceId,String paymentId,String cashupId,String approvalId,String approver,
                          String depositId,long amount,LocalDate date,String capturedBy) { }
    public record Entry(String organisation,String externalInvoice,String accountId,String accountCode,String hash,
                        String payload,String key,String status,String externalPayment,String outcome) { }
    @Transactional
    public Payment approved(RecurringXeroPostingJournal.Selection s,String org,String external,String role,Consumer<LocalDate> coverage) {
        var result=capture.status(s,org,external,role,coverage);
        if(!"PAYMENT_CAPTURED_LOCAL".equals(result.get("status")) || !"APPROVED".equals(result.get("cashupStatus")))
            throw new IllegalStateException("Captured payment and approved EFT cashup required");
        List<Payment> rows=jdbc.query("""
            SELECT p.invoice_id,p.invoice_payment_id,p.cashup_id,c.approval_request_id,a.final_action_by,
                   p.bank_transaction_id,p.amount_cents,p.payment_date,p.captured_by
              FROM reseller_recurring_billing_payment_capture p JOIN cashup c ON c.id=p.cashup_id
              JOIN approval_request a ON a.id=c.approval_request_id AND a.reference_id=c.id
             WHERE p.invoice_id=? AND p.xero_organisation_id=? AND p.xero_invoice_id=?
               AND c.status='APPROVED' AND a.approval_type='CASHUP' AND a.status='APPROVED'
               AND a.final_action_at IS NOT NULL AND a.final_action_by IS NOT NULL
             FOR UPDATE
            """,(r,n)->new Payment(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
              r.getString(6),r.getLong(7),r.getObject(8,LocalDate.class),r.getString(9)),s.invoiceId(),org,external);
        if(rows.size()!=1) throw new IllegalStateException("Approved cashup request missing or inconsistent");
        return rows.get(0);
    }
    private static void requireTenant(RecurringXeroPostingJournal.Selection s) {
        if(s==null||s.tenant()==null||s.tenant().isBlank()||!Objects.equals(s.tenant(),TenantContext.getCurrentTenant()))
            throw new IllegalStateException("Recurring payment tenant mismatch");
    }
    private void requireTransaction(RecurringXeroPostingJournal.Selection s) {
        requireTenant(s);
        if(!TransactionSynchronizationManager.isActualTransactionActive()||!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT DATABASE()=? AND @@autocommit=0",Boolean.class,s.tenant())))
            throw new IllegalStateException("Bound tenant payment transaction required");
    }
    public Entry entry(RecurringXeroPostingJournal.Selection s) {
        requireTenant(s);
        return jdbc.execute((ConnectionCallback<Entry>) c->{
            try(var stmt=c.createStatement();var rs=stmt.executeQuery("SELECT DATABASE()")) {
                if(!rs.next()||!s.tenant().equals(rs.getString(1))) throw new IllegalStateException("Incorrect tenant schema");
            }
            String sql="""
                SELECT organisation_id,xero_invoice_id,account_id,account_code,approval_hash,payload_json,request_key,status,xero_payment_id,last_outcome
                  FROM reseller_recurring_billing_xero_payment WHERE invoice_id=? AND client_tenant_id=? AND assignment_id=? AND period_index=?
                """;
            // Every write transaction locks the invoice via capture.status first; journal is locked second.
            if(TransactionSynchronizationManager.isActualTransactionActive()) sql+=" FOR UPDATE";
            try(var stmt=c.prepareStatement(sql)) {
                stmt.setString(1,s.invoiceId());stmt.setString(2,s.client());stmt.setString(3,s.assignment());stmt.setInt(4,s.period());
                try(var rs=stmt.executeQuery()) {
                    return rs.next()?new Entry(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),
                            rs.getString(6),rs.getString(7),rs.getString(8),rs.getString(9),rs.getString(10)):null;
                }
            }
        });
    }
    @Transactional
    public void reserve(RecurringXeroPostingJournal.Selection s,String org,String external,String role,Consumer<LocalDate> coverage,
                        Payment expected,String account,String code,String hash,String payload,String key,String operator,String evidence) {
        if(!expected.equals(approved(s,org,external,role,coverage))) throw new IllegalStateException("Local payment or cashup approval changed");
        requireTransaction(s);
        if(entry(s)!=null) throw new IllegalStateException("Payment already reserved; check status");
        if(jdbc.update("""
            INSERT INTO reseller_recurring_billing_xero_payment
              (invoice_id,client_tenant_id,assignment_id,period_index,invoice_payment_id,cashup_approval_id,organisation_id,xero_invoice_id,
               account_id,account_code,approval_hash,payload_json,request_key,authorised_by,evidence_reference,status,last_outcome)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'RESERVED','WRITE_NOT_CONFIRMED')
            """,s.invoiceId(),s.client(),s.assignment(),s.period(),expected.paymentId(),expected.approvalId(),org,external,account,code,hash,payload,key,operator,evidence)!=1)
            throw new IllegalStateException("Unable to reserve payment");
    }
    @Transactional
    public void confirm(RecurringXeroPostingJournal.Selection s,String org,String external,String role,Consumer<LocalDate> coverage,
                        Payment expected,Entry reserved,String paymentId,String operator) {
        if(!expected.equals(approved(s,org,external,role,coverage))) throw new IllegalStateException("Local payment or cashup changed");
        requireTransaction(s);
        Entry current=entry(s);
        if(current==null||reserved==null||!reserved.hash().equals(current.hash())||!org.equals(current.organisation())
                ||!external.equals(current.externalInvoice())||!reserved.accountId().equals(current.accountId())
                ||!reserved.accountCode().equals(current.accountCode())||!reserved.key().equals(current.key())
                ||!reserved.payload().equals(current.payload())) throw new IllegalStateException("Reservation changed");
        if("POSTED".equals(current.status())) {
            if(!paymentId.equals(current.externalPayment())) throw new IllegalStateException("External payment mismatch");
            return;
        }
        if(jdbc.update("""
            UPDATE invoice_payment SET xero_payment_id=?,xero_sync_status='POSTED',xero_sync_error=NULL,xero_synced_at=CURRENT_TIMESTAMP
              WHERE id=? AND invoice_id=? AND status='POSTED' AND xero_payment_id IS NULL AND xero_sync_status='NOT_POSTED'
            """,paymentId,expected.paymentId(),s.invoiceId())!=1) throw new IllegalStateException("Local payment confirmation conflict");
        if(jdbc.update("""
            UPDATE reseller_recurring_billing_xero_payment SET status='POSTED',xero_payment_id=?,confirmed_by=?,confirmed_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP,last_outcome='EXACT_READBACK_MATCH'
              WHERE invoice_id=? AND approval_hash=? AND status IN ('RESERVED','RECONCILIATION_REQUIRED')
            """,paymentId,operator,s.invoiceId(),current.hash())!=1) throw new IllegalStateException("Reservation confirmation conflict");
    }
    @Transactional
    public void uncertain(RecurringXeroPostingJournal.Selection s,String hash,String operator) {
        requireTransaction(s);
        jdbc.update("""
          UPDATE reseller_recurring_billing_xero_payment SET status='RECONCILIATION_REQUIRED',
             last_outcome='WRITE_OR_READBACK_UNCERTAIN',last_checked_by=?,last_checked_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP
           WHERE invoice_id=? AND client_tenant_id=? AND assignment_id=? AND period_index=? AND approval_hash=?
             AND status IN ('RESERVED','RECONCILIATION_REQUIRED')
          """,operator,s.invoiceId(),s.client(),s.assignment(),s.period(),hash);
    }
}
