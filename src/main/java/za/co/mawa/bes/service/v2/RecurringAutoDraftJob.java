package za.co.mawa.bes.service.v2;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.controller.v2.ResellerRecurringBillingControllerV2;
import za.co.mawa.bes.service.RecurringAutoDraftRules;
import za.co.mawa.bes.service.TenantAdminService;

/** Runs only for the explicitly configured active test reseller. Each client is a separate transaction. */
@Service @RequiredArgsConstructor @Slf4j
public class RecurringAutoDraftJob {
    private final Environment environment;
    private final TenantAdminService admin;
    private final JdbcTemplate jdbc;
    private final BackgroundExecutionContextService background;
    private final ResellerRecurringBillingControllerV2 billing;
    @org.springframework.beans.factory.annotation.Autowired
    private RecurringRetailRunJournal runJournal;
    @Value("${mawa.recurring-billing.retail-auto-draft-test-enabled:false}") private boolean enabled;
    @Value("${mawa.recurring-billing.retail-draft-enabled:false}") private boolean draftEnabled;
    @Value("${mawa.recurring-billing.retail-auto-draft-test-tenant:}") private String tenant;

    @Scheduled(fixedDelayString="${mawa.recurring-billing.retail-auto-draft-interval-ms:900000}",
               initialDelayString="${mawa.recurring-billing.retail-auto-draft-initial-delay-ms:60000}")
    public void run() {
        if (!enabled || !draftEnabled || !RecurringAutoDraftRules.enabled(environment.getActiveProfiles(),tenant,tenant)) return;
        try {
            long matches=admin.getAll().stream().filter(t -> t!=null && tenant.equals(t.getId()) && "ACTIVE".equals(t.getStatus())).count();
            if (matches!=1) return;
            TenantContext.setCurrentTenant(tenant);
            background.establish();
            // No global tenant sweep. Only approved, explicitly enabled agreements in the selected schema.
            var agreements=jdbc.queryForList("""
                    SELECT client_tenant_id, revision_id FROM reseller_recurring_billing_agreement
                    WHERE auto_draft_enabled=TRUE AND status='APPROVED_POSTING_DISABLED'
                    ORDER BY revision_id
                    """);
            for (var agreement:agreements) {
                long revision=((Number)agreement.get("revision_id")).longValue();
                try {
                    String client=(String)agreement.get("client_tenant_id");
                    String result=runJournal.run(client,revision,null,"AUTO_DRAFT","BGUSER",null,
                            ()->billing.processAutomaticDraft(client,revision));
                    if ("DRAFT_CREATED".equals(result)) log.info("Recurring test draft generated: tenant={}, revision={}",tenant,revision);
                } catch (Exception ex) {
                    log.warn("Recurring test draft failed: tenant={}, revision={}, type={}",tenant,revision,ex.getClass().getSimpleName());
                }
            }
        } catch (Exception ex) {
            log.warn("Recurring test draft scan failed: tenant={}, type={}",tenant,ex.getClass().getSimpleName());
        } finally {
            background.clear(); TenantContext.clear();
        }
    }
}
