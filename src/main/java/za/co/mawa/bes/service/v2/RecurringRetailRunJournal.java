package za.co.mawa.bes.service.v2;

import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import za.co.mawa.bes.configuration.context.TenantContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Audit outside the financial transaction. Unknown outcomes remain visible as STARTED. */
@Service
public class RecurringRetailRunJournal {
    private final JdbcTemplate jdbc;
    public RecurringRetailRunJournal(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    public String run(String client,long revision,Integer index,String mode,String actor,String evidence,
                      Supplier<String> work) {
        String tenant=TenantContext.getCurrentTenant();
        if (tenant==null || tenant.isBlank() || client==null || client.length()>64 || revision<=0
                || TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Retail run journal requires isolated tenant context outside financial transaction");
        String id=UUID.randomUUID().toString();
        if (jdbc.update("""
            INSERT INTO reseller_recurring_billing_run(id,revision_id,client_tenant_id,period_index,
                  run_mode,actor,evidence_reference,status)
            SELECT ?,?,?,?,?,?,?,'STARTED' FROM DUAL WHERE DATABASE()=?
            """,id,revision,client,index,mode,actor,evidence,tenant)!=1)
            throw new IllegalStateException("Retail run journal tenant mismatch");
        String status;
        try { status=work.get(); }
        catch (RuntimeException ex) { finish(id,tenant,"FAILED_REVIEW"); throw ex; }
        finish(id,tenant,status);
        return status;
    }
    private void finish(String id,String tenant,String status) {
        if (status==null || !status.matches("[A-Z_]{1,48}")
                || jdbc.update("""
                UPDATE reseller_recurring_billing_run SET status=?,finished_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND status='STARTED' AND DATABASE()=?
                """,status,id,tenant)!=1)
            throw new IllegalStateException("Retail run outcome requires reconciliation");
    }
}
