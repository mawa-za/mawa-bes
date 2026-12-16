package za.co.mawa.bes.service.v2;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.Session;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.dto.v2.invoice.CaptureInvoicePaymentDto;
import za.co.mawa.bes.service.UserAccessService;
import za.co.mawa.bes.xero.RecurringBillingReadinessRules;
import za.co.mawa.bes.xero.RecurringXeroPostingJournal;
import za.co.mawa.bes.xero.RecurringXeroPostingRules;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/** Actual local EFT capture using the normal invoice payment engine. No Xero payment or email submission. */
@Service
public class RecurringPaymentCaptureService {
    private static final String PERMISSION = "reseller-recurring-billing-payment-capture-test";
    private static final ZoneId CAT = ZoneId.of("Africa/Johannesburg");
    private final JdbcTemplate jdbc;
    private final RecurringXeroPostingJournal journal;
    private final InvoicePaymentService payments;
    private final BankTransactionService bank;
    private final UserAccessService access;
    @PersistenceContext private EntityManager em;
    @Value("${mawa.recurring-billing.retail-payment-capture-test-enabled:false}") private boolean enabled;
    @Value("${mawa.recurring-billing.retail-payment-capture-test-tenant:}") private String tenant;
    @Value("${spring.profiles.active:}") private String profile;
    @Value("${mawa.recurring-billing.retail-xero-test-enabled:false}") private boolean xeroEnabled;
    @Value("${mawa.recurring-billing.retail-xero-test-pairs:}") private String xeroPairs;

    public RecurringPaymentCaptureService(JdbcTemplate jdbc, RecurringXeroPostingJournal journal,
            InvoicePaymentService payments, BankTransactionService bank, UserAccessService access) {
        this.jdbc=jdbc; this.journal=journal; this.payments=payments; this.bank=bank; this.access=access;
    }

    public boolean available(String role) {
        return RecurringPaymentCaptureRules.allowed(enabled, profile, tenant, TenantContext.getCurrentTenant())
                && !UserContext.isPlatformSession() && !UserContext.isBackgroundSession()
                && UserContext.getHandoffId()==null && UserContext.getSupportGrantId()==null
                && !UserContext.isExternalTransactionsBlocked()
                && access.hasPermission(PERMISSION, role)
                && access.hasPermission("reseller-recurring-billing-configure", role)
                && access.hasPermission("reseller-recurring-billing-xero-test", role)
                && access.hasPermission("reseller-recurring-billing-payment-preview", role)
                && access.hasPermission("bank-deposit-reconcile", role)
                && access.hasWorkcentreAccess("bank-transactions", role);
    }

    private String require(RecurringXeroPostingJournal.Selection selection, String organisation, String role) {
        if(selection==null || !available(role) || !Objects.equals(selection.tenant(),TenantContext.getCurrentTenant())
                || !RecurringXeroPostingRules.allowed(xeroEnabled,profile,xeroPairs,selection.tenant(),organisation))
            throw new AccessDeniedException("Recurring payment capture is restricted to authorised isolated test tenants");
        String operator=UserContext.getCurrentUserId();
        if(operator==null || operator.isBlank() || operator.length()>255)
            throw new AccessDeniedException("Authenticated employee required");
        return operator;
    }

    public static String approvalHash(RecurringXeroPostingJournal.Posted posted, BankTransactionService.BankDeposit deposit) {
        var entry=posted.entry(); var selection=posted.snapshot().selection();
        return RecurringPaymentCaptureRules.approvalHash(selection.tenant(),selection.invoiceId(),entry.snapshotHash(),
                entry.organisation(),entry.externalId(),entry.approvalHash(),deposit.depositId(),deposit.transactionId(),
                deposit.amountCents(),deposit.date(),deposit.reference(),deposit.accountNumber());
    }

    /** Refuse writes if JDBC and Hibernate are not using the same physical tenant transaction. */
    private void assertTransaction(String expectedTenant) {
        if(!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Recurring payment requires an active transaction");
        String jpa=em.unwrap(Session.class).doReturningWork(c -> {
            try(var stmt=c.createStatement(); var rs=stmt.executeQuery("SELECT DATABASE(), CONNECTION_ID(), @@autocommit")) {
                if(!rs.next() || !expectedTenant.equals(rs.getString(1)) || c.getAutoCommit() || rs.getInt(3)!=0)
                    throw new IllegalStateException("Hibernate tenant transaction not established");
                return rs.getString(2);
            }
        });
        String sql=jdbc.queryForObject("SELECT CONNECTION_ID() FROM DUAL WHERE DATABASE()=? AND @@autocommit=0",String.class,expectedTenant);
        if(!jpa.equals(sql)) throw new IllegalStateException("Recurring payment JDBC and JPA do not share the same transaction");
    }

    private void lockInvoice(RecurringXeroPostingJournal.Selection s) {
        List<String> rows=jdbc.queryForList("SELECT id FROM invoice WHERE id=? AND source_type='RESELLER_RECURRING' FOR UPDATE",String.class,s.invoiceId());
        if(rows.size()!=1) throw new IllegalStateException("Recurring invoice not found");
    }

    private record Captured(long revision,int period,String client,String assignment,String organisation,String externalId,
                            long deposit,long amount,LocalDate date,String batch,String receipt,String payment,
                            String cashup,String initialCashupApproval,String hash,String status) { }

    private Captured existing(String invoiceId) {
        List<Captured> rows=jdbc.query("""
                SELECT revision_id,period_index,client_tenant_id,assignment_id,xero_organisation_id,xero_invoice_id,
                       bank_transaction_id,amount_cents,payment_date,payment_batch_id,receipt_id,invoice_payment_id,cashup_id,initial_cashup_approval_id,approval_hash,status
                  FROM reseller_recurring_billing_payment_capture WHERE invoice_id=? FOR UPDATE
                """,(rs,n)->new Captured(rs.getLong(1),rs.getInt(2),rs.getString(3),rs.getString(4),rs.getString(5),
                rs.getString(6),rs.getLong(7),rs.getLong(8),rs.getObject(9,LocalDate.class),rs.getString(10),rs.getString(11),
                rs.getString(12),rs.getString(13),rs.getString(14),rs.getString(15),rs.getString(16)),invoiceId);
        return rows.isEmpty()?null:rows.get(0);
    }

    private void requirePosting(RecurringXeroPostingJournal.Posted posted,String organisation,String externalId) {
        if(!organisation.equals(posted.entry().organisation()) || !externalId.equals(posted.entry().externalId()))
            throw new IllegalStateException("Confirmed Xero organisation or invoice changed");
    }

    /** Verify the committed payment links and actual financial state, not just a successful HTTP response. */
    private Map<String,Object> capturedResult(RecurringXeroPostingJournal.Selection s, String organisation,String externalId,
            Captured row, Consumer<LocalDate> coverage) {
        if(row==null || row.period()!=s.period() || !s.client().equals(row.client()) || !s.assignment().equals(row.assignment())
                || !organisation.equals(row.organisation()) || !externalId.equals(row.externalId()) || !"LOCAL_CAPTURED".equals(row.status()))
            throw new IllegalStateException("Recurring payment journal does not match the selected invoice");
        var posted=em.unwrap(Session.class).doReturningWork(c->journal.settledSnapshotInTransaction(c,s));
        requirePosting(posted,organisation,externalId);
        coverage.accept(posted.snapshot().start());
        if(row.revision()!=posted.snapshot().revision() || row.amount()!=posted.snapshot().total())
            throw new IllegalStateException("Recurring payment does not match the immutable invoice");
        // Current locking read: verify receipt, full allocation, batch and EFT cashup links still exist.
        List<Map<String,Object>> links=jdbc.queryForList("""
            SELECT pb.payment_batch_no AS paymentBatchNo,r.receipt_no AS receiptNo,c.cashup_no AS cashupNo,
                   c.status AS cashupStatus,c.approval_request_id AS cashupApprovalId
              FROM payment_batch pb JOIN receipt r ON r.payment_batch_id=pb.id
              JOIN receipt_allocation ra ON ra.receipt_id=r.id AND ra.allocation_type='INVOICE'
              JOIN bank_transaction_allocation ba ON ba.allocation_type='PAYMENT_BATCH' AND ba.object_id=pb.id
              JOIN bank_transaction bt ON bt.id=ba.bank_transaction_id
              JOIN cashup_receipt cr ON cr.receipt_id=r.id AND cr.legacy_transaction_id=pb.id
              JOIN cashup c ON c.id=cr.cashup_id AND c.legacy_transaction_id=pb.id
             WHERE pb.id=? AND r.id=? AND ra.reference_id=? AND c.id=?
               AND pb.source_type='INVOICE' AND r.source_type='INVOICE'
               AND pb.status='POSTED' AND r.status='POSTED' AND ra.status='POSTED'
               AND pb.payment_method='EFT' AND r.payment_method='EFT' AND cr.payment_method='EFT'
               AND pb.bank_deposit_id=? AND ba.bank_transaction_id=? AND ba.released_at IS NULL
               AND NOT EXISTS (SELECT 1 FROM bank_transaction_allocation other_allocation
                   WHERE other_allocation.bank_transaction_id=bt.id AND other_allocation.released_at IS NULL
                     AND other_allocation.id<>ba.id)
               AND bt.amount_cents=? AND bt.reference_text=? AND bt.transaction_date=?
               AND pb.total_amount_cents=? AND r.total_amount_cents=? AND ra.amount_cents=? AND ba.amount_cents=?
               AND cr.amount_cents=? AND c.total_cents=? AND c.receipt_count=1 AND c.source='ERP_ONLINE_EFT'
               AND pb.received_from_partner_id=? AND r.received_from_partner_id=?
               AND DATE(pb.payment_date)=? AND DATE(r.receipt_date)=?
             FOR UPDATE
            """,row.batch(),row.receipt(),s.invoiceId(),row.cashup(),row.deposit(),row.deposit(),
                row.amount(),posted.snapshot().invoiceNo(),row.date(),row.amount(),row.amount(),row.amount(),row.amount(),
                row.amount(),row.amount(),posted.snapshot().partnerId(),posted.snapshot().partnerId(),row.date(),row.date());
        if(links.size()!=1) throw new IllegalStateException("Local payment, receipt, deposit or cashup requires reconciliation; do not capture again");
        Map<String,Object> result=new LinkedHashMap<>(links.get(0));
        result.put("invoiceId",s.invoiceId()); result.put("testOnly",true); result.put("status","PAYMENT_CAPTURED_LOCAL");
        result.put("depositId",BankTransactionService.formatId(row.deposit())); result.put("paymentDate",row.date());
        result.put("amountCents",row.amount()); result.put("balanceCents",0L); result.put("paymentBatchId",row.batch());
        result.put("receiptId",row.receipt()); result.put("invoicePaymentId",row.payment()); result.put("cashupId",row.cashup());
        result.put("initialCashupApprovalId",row.initialCashupApproval());
        String externalStatus=jdbc.queryForObject("SELECT xero_sync_status FROM invoice_payment WHERE id=?",String.class,row.payment());
        result.put("xeroPaymentStatus",externalStatus); result.put("allocationAllowed",false);
        return result;
    }

    /** No financial mutation or Xero write; useful after a lost capture response. */
    @Transactional
    public Map<String,Object> status(RecurringXeroPostingJournal.Selection s,String organisation,String externalId,
                                    String role,Consumer<LocalDate> coverage) {
        require(s,organisation,role); assertTransaction(s.tenant()); lockInvoice(s);
        Captured row=existing(s.invoiceId());
        if(row!=null) return capturedResult(s,organisation,externalId,row,coverage);
        var posted=em.unwrap(Session.class).doReturningWork(c->journal.postedSnapshotInTransaction(c,s));
        requirePosting(posted,organisation,externalId); coverage.accept(posted.snapshot().start());
        return Map.of("invoiceId",s.invoiceId(),"testOnly",true,"status","PAYMENT_NOT_CAPTURED","allocationAllowed",false);
    }

    /** The normal ERP payment, bank allocation, receipt, cashup approval and audit journal commit together. */
    @Transactional
    public Map<String,Object> capture(RecurringXeroPostingJournal.Selection s,String organisation,String externalId,
            String role,String depositId,String approvedHash,String evidence,boolean confirmed,Consumer<LocalDate> coverage) {
        String operator=require(s,organisation,role);
        if(!confirmed) throw new IllegalArgumentException("Explicit local payment confirmation required");
        String reference=RecurringBillingReadinessRules.evidence(evidence);
        long bankId=BankTransactionService.parseId(depositId);
        assertTransaction(s.tenant()); lockInvoice(s);
        Captured previous=existing(s.invoiceId());
        if(previous!=null) {
            if(previous.deposit()!=bankId) throw new IllegalStateException("Invoice already captured with another deposit");
            RecurringPaymentCaptureRules.requireHash(previous.hash(),approvedHash);
            return capturedResult(s,organisation,externalId,previous,coverage);
        }
        var posted=em.unwrap(Session.class).doReturningWork(c->journal.postedSnapshotInTransaction(c,s));
        requirePosting(posted,organisation,externalId); var snapshot=posted.snapshot();
        if(!RecurringPaymentCaptureRules.independent(operator,snapshot.creator(),snapshot.issuer()))
            throw new AccessDeniedException("Payment capture requires an operator other than the draft creator or local issuer");
        coverage.accept(snapshot.start());
        var credit=bank.requireExactCreditForUpdate(depositId,snapshot.total(),snapshot.invoiceNo(),snapshot.date(),LocalDate.now(CAT));
        String hash=RecurringPaymentCaptureRules.requireHash(approvalHash(posted,credit),approvedHash);
        // No amount, date, payee, method or actor is accepted from the browser.
        var request=new CaptureInvoicePaymentDto(); request.setAmountCents(snapshot.total()); request.setPaymentMethod("EFT");
        request.setBankDepositId(credit.depositId()); request.setPaymentDate(credit.date()); request.setCreatedBy(operator);
        request.setReference(credit.depositId()); request.setDeviceId("ERP-ONLINE"); request.setEmployeeResponsible(operator);
        request.setNotes("MWE-302 isolated recurring EFT test payment; Xero payment not submitted");
        var batch=payments.captureRecurringEft(s.invoiceId(),request);
        em.flush();
        if(batch.getReceipts()==null || batch.getReceipts().size()!=1) throw new IllegalStateException("Expected exactly one payment receipt");
        String receipt=batch.getReceipts().get(0).getId();
        List<String> paymentIds=jdbc.queryForList("SELECT id FROM invoice_payment WHERE invoice_id=? AND receipt_id=? AND status='POSTED' FOR UPDATE",String.class,s.invoiceId(),receipt);
        List<Map<String,Object>> cashups=jdbc.queryForList("SELECT id AS cashupId,approval_request_id AS approvalId FROM cashup WHERE source='ERP_ONLINE_EFT' AND legacy_transaction_id=? AND approval_request_id IS NOT NULL AND approval_request_id<>'' FOR UPDATE",batch.getId());
        if(paymentIds.size()!=1 || cashups.size()!=1) throw new IllegalStateException("Expected one payment and one submitted EFT cashup");
        // Recheck authorisation coverage before commit; remote assignment changes are not a distributed transaction.
        coverage.accept(snapshot.start()); assertTransaction(s.tenant());
        int inserted=jdbc.update("""
            INSERT INTO reseller_recurring_billing_payment_capture
            (invoice_id,revision_id,period_index,client_tenant_id,assignment_id,xero_organisation_id,xero_invoice_id,
             bank_transaction_id,amount_cents,payment_date,payment_batch_id,receipt_id,invoice_payment_id,cashup_id,initial_cashup_approval_id,
             approval_hash,evidence_reference,captured_by,status)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'LOCAL_CAPTURED')
            """,s.invoiceId(),snapshot.revision(),s.period(),s.client(),s.assignment(),organisation,externalId,
                bankId,snapshot.total(),credit.date(),batch.getId(),receipt,paymentIds.get(0),cashups.get(0).get("cashupId"),
                cashups.get(0).get("approvalId"),hash,reference,operator);
        if(inserted!=1) throw new IllegalStateException("Recurring payment journal not committed");
        return capturedResult(s,organisation,externalId,existing(s.invoiceId()),coverage);
    }
}
