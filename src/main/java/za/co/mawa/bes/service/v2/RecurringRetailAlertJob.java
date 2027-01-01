package za.co.mawa.bes.service.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.service.TenantAdminService;
import za.co.mawa.bes.service.QueuedOutgoingEmailService;
import za.co.mawa.bes.service.SharedOutgoingEmailService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;

/** Explicit approved tenant=administrator mailbox map. No cross-tenant sweep or personal data in mail. */
@Service
public class RecurringRetailAlertJob {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RecurringRetailAlertJob.class);
    private final TenantAdminService admin;
    private final BackgroundExecutionContextService background;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final QueuedOutgoingEmailService queue;
    @Value("${mawa.recurring-billing.retail-alerts.enabled:false}") private boolean enabled;
    @Value("${mawa.recurring-billing.retail-alerts.recipients:}") private String recipients;
    public RecurringRetailAlertJob(TenantAdminService admin,BackgroundExecutionContextService background,JdbcTemplate jdbc,
            ObjectMapper json,QueuedOutgoingEmailService queue){
        this.admin=admin;this.background=background;this.jdbc=jdbc;this.json=json;this.queue=queue;
    }
    @Scheduled(cron="${mawa.recurring-billing.retail-alerts.cron:0 20 8 * * *}",zone="Africa/Johannesburg")
    public void run(){
        if(!enabled||recipients==null||recipients.isBlank())return;
        var configured=new LinkedHashMap<String,String>();
        try{
            for(String entry:recipients.split(",",-1)){
                String[] pair=entry.trim().split("=",2);
                if(pair.length!=2||!pair[0].matches("[A-Za-z0-9_-]{1,64}")||
                        configured.putIfAbsent(pair[0],SharedOutgoingEmailService.validatedSingleAddress(pair[1].trim()))!=null)
                    throw new IllegalArgumentException("Invalid or duplicate alert recipient");
            }
        }catch(RuntimeException ex){LOG.warn("Invalid retail alert configuration");return;}
        LocalDate today=LocalDate.now(ZoneId.of("Africa/Johannesburg"));
        for(var entry:configured.entrySet()){
            String tenant=entry.getKey();
            try{
                if(admin.getAll().stream().filter(t->t!=null&&tenant.equals(t.getId())&&"ACTIVE".equals(t.getStatus())).count()!=1)continue;
                var profile=json.readTree(admin.getResellerProfile(tenant));
                if(!tenant.equals(profile.path("tenantId").asText())||!"ACTIVE".equals(profile.path("status").asText())||
                        !profile.path("mayInvoiceClients").asBoolean(false))continue;
                String from=profile.path("agreementStartDate").asText(""),to=profile.path("agreementEndDate").asText("");
                if(!from.isBlank()&&LocalDate.parse(from).isAfter(today)||!to.isBlank()&&LocalDate.parse(to).isBefore(today))continue;
                TenantContext.setCurrentTenant(tenant);background.establish();
                if(!tenant.equals(jdbc.queryForObject("SELECT DATABASE()",String.class)))throw new SecurityException("Schema mismatch");
                Long count=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM reseller_recurring_billing_run r
                    WHERE (r.status='STARTED' AND r.started_at<CURRENT_TIMESTAMP-INTERVAL 1 HOUR)
                        OR (r.status='FAILED_REVIEW' AND r.id=(SELECT x.id FROM reseller_recurring_billing_run x
                            WHERE x.client_tenant_id=r.client_tenant_id AND x.revision_id=r.revision_id
                            ORDER BY x.started_at DESC,x.id DESC LIMIT 1))
                    """,Long.class);
                if(count!=null&&count>0)queue.queueWithStableKey(entry.getValue(),"MAWA recurring billing requires review",
                    "<html><body><p>Review recurring billing exceptions in your reseller billing portfolio.</p></body></html>",
                    List.of(),"RECURRING_BILLING_ALERT","RECURRING-REVIEW-"+today,"retail-recurring-review-"+today);
            }catch(Exception ex){LOG.warn("Recurring retail alert unavailable: {}",ex.getClass().getSimpleName());}
            finally{background.clear();TenantContext.clear();}
        }
    }
}
