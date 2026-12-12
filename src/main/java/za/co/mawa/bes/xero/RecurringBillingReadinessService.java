package za.co.mawa.bes.xero;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.annotation.Transactional;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.service.SharedOutgoingEmailService;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.sql.Connection;
import java.sql.SQLException;

/** Test-only recipient evidence. A verified contact does not authorise delivery. */
@Service
public class RecurringBillingReadinessService {
    private final EntityManager em;
    private final RecurringXeroPostingJournal journal;
    @Value("${mawa.recurring-billing.retail-readiness-test-enabled:false}") private boolean enabled;
    @Value("${mawa.recurring-billing.retail-readiness-test-tenant:}") private String tenant;
    @Value("${spring.profiles.active:}") private String profile;
    public RecurringBillingReadinessService(EntityManager em, RecurringXeroPostingJournal journal) {
        this.em=em; this.journal=journal;
    }
    public boolean available() {
        return RecurringBillingReadinessRules.allowed(enabled,profile,tenant,TenantContext.getCurrentTenant());
    }
    private void require(RecurringXeroPostingJournal.Selection selection) {
        if (!available() || !selection.tenant().equals(TenantContext.getCurrentTenant()))
            throw new AccessDeniedException("Recurring readiness checks disabled for this tenant");
    }
    private record Contact(String type,String address) { }
    private Contact contact(Connection c, String partner, LocalDate today) throws SQLException {
        var rows=new ArrayList<Contact>();
        try(var ps=c.prepareStatement("""
            SELECT type,value FROM partner_contact WHERE partner=? AND UPPER(type) IN ('EMAIL','EMAIL-ADDRESS','E-MAIL')
              AND (valid_from IS NULL OR valid_from<=?) AND (valid_to IS NULL OR valid_to>=?) FOR UPDATE
            """)) {
            ps.setString(1,partner);ps.setObject(2,today);ps.setObject(3,today);
            try(var rs=ps.executeQuery()) {while(rs.next()) rows.add(new Contact(rs.getString(1),rs.getString(2)));}
        }
        if(rows.size()!=1) throw new IllegalStateException("Exactly one current customer email contact is required");
        var row=rows.get(0);
        return new Contact(row.type(),SharedOutgoingEmailService.validatedSingleAddress(row.address()));
    }
    @Transactional
    public Map<String,Object> recipient(RecurringXeroPostingJournal.Selection selection, String approvedHash, String evidence,
                                       boolean verify) {
        require(selection);
        String operator=UserContext.getCurrentUserId();
        if(operator==null||operator.isBlank()||operator.length()>255) throw new AccessDeniedException("Employee required");
        return em.unwrap(Session.class).doReturningWork(c -> {
            var posted=journal.postedSnapshotInTransaction(c,selection);
            var s=posted.snapshot();
            LocalDate today=LocalDate.now(ZoneId.of("Africa/Johannesburg"));
            Contact contact=contact(c,s.partnerId(),today);
            String hash=RecurringXeroPostingRules.fingerprint("recipient-v1",s.hash(),posted.entry().organisation(),posted.entry().approvalHash(),posted.entry().externalId(),contact.type(),contact.address());
            String existingHash=null;
            try(var ps=c.prepareStatement("SELECT recipient_hash FROM reseller_recurring_billing_recipient_review WHERE invoice_id=? FOR UPDATE")) {
                ps.setString(1,selection.invoiceId());try(var rs=ps.executeQuery()){if(rs.next()) existingHash=rs.getString(1);}
            }
            if(verify) {
                if(!hash.equals(approvedHash)) throw new IllegalArgumentException("Review the current customer contact first");
                String ref=RecurringBillingReadinessRules.evidence(evidence);
                if(existingHash!=null && !hash.equals(existingHash)) throw new IllegalStateException("Changed recipient requires a new review workflow; delivery remains blocked");
                if(existingHash==null) {
                    try(var ps=c.prepareStatement("""
                        INSERT INTO reseller_recurring_billing_recipient_review
                        (invoice_id,revision_id,period_index,client_tenant_id,assignment_id,partner_id,contact_type,recipient,recipient_hash,evidence_reference,verified_by)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?)
                        """)) {
                        Object[] args={selection.invoiceId(),s.revision(),selection.period(),selection.client(),selection.assignment(),s.partnerId(),contact.type(),contact.address(),hash,ref,operator};
                        for(int i=0;i<args.length;i++) ps.setObject(i+1,args[i]);
                        if(ps.executeUpdate()!=1) throw new IllegalStateException("Recipient evidence not saved");
                    }
                    existingHash=hash;
                }
            }
            var result=new LinkedHashMap<String,Object>();
            result.put("invoiceId",selection.invoiceId());result.put("testOnly",true);
            result.put("status",existingHash==null?"RECIPIENT_PREVIEW":hash.equals(existingHash)?"RECIPIENT_REVIEWED":"RECIPIENT_CHANGED");
            result.put("recipient",contact.address());result.put("recipientHash",hash);
            result.put("deliveryAllowed",false);return result;
        });
    }
}
