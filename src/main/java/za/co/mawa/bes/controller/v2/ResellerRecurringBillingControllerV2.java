package za.co.mawa.bes.controller.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.service.ResellerRecurringBillingTerms;
import za.co.mawa.bes.service.RecurringProrationRules;
import za.co.mawa.bes.service.TenantAdminService;
import za.co.mawa.bes.service.UserAccessService;
import za.co.mawa.bes.xero.XeroVatCalculation;
import za.co.mawa.bes.xero.RecurringXeroPostingJournal;
import za.co.mawa.bes.xero.RecurringXeroPostingService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Tenant-local retail billing. Draft and test-only local issuance are separately opt-in. */
@RestController
@RequestMapping("/v2/reseller-portal/clients/{clientId}/recurring-billing")
public class ResellerRecurringBillingControllerV2 {
    private final TenantAdminService admin;
    private final UserAccessService access;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired
    private za.co.mawa.bes.service.v2.RecurringRetailRunJournal runJournal;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.transaction.PlatformTransactionManager billingTransactionManager;
    @org.springframework.beans.factory.annotation.Autowired
    private za.co.mawa.bes.service.InvoiceService invoices;
    @org.springframework.beans.factory.annotation.Autowired
    private RecurringXeroPostingService recurringXero;
    @org.springframework.beans.factory.annotation.Autowired
    private za.co.mawa.bes.xero.RecurringInvoiceEmailService recurringEmail;
    @org.springframework.beans.factory.annotation.Autowired
    private za.co.mawa.bes.xero.RecurringBillingReadinessService readiness;
    @org.springframework.beans.factory.annotation.Autowired
    private RecurringXeroPostingJournal postingJournal;
    @org.springframework.beans.factory.annotation.Autowired
    private za.co.mawa.bes.service.v2.BankTransactionService bankTransactions;
    @org.springframework.beans.factory.annotation.Autowired
    private za.co.mawa.bes.service.v2.RecurringPaymentCaptureService recurringPayments;
    @org.springframework.beans.factory.annotation.Autowired
    private za.co.mawa.bes.xero.RecurringXeroPaymentService recurringXeroPayments;
    @org.springframework.beans.factory.annotation.Value("${mawa.recurring-billing.retail-draft-enabled:false}")
    private boolean draftEnabled;
    @org.springframework.beans.factory.annotation.Value("${mawa.recurring-billing.retail-advance-enabled:false}")
    private boolean retailAdvanceEnabled;
    @org.springframework.beans.factory.annotation.Value("${mawa.recurring-billing.retail-local-issue-enabled:false}")
    private boolean localIssueEnabled;
    @org.springframework.beans.factory.annotation.Value("${mawa.recurring-billing.retail-catchup-tenants:}")
    private String catchupTenants = "";
    @org.springframework.beans.factory.annotation.Value("${mawa.recurring-billing.retail-auto-draft-test-enabled:false}")
    private boolean autoDraftEnabled;
    @org.springframework.beans.factory.annotation.Value("${mawa.recurring-billing.retail-auto-draft-test-tenant:}")
    private String autoDraftTenant = "";
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment environment;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    public ResellerRecurringBillingControllerV2(TenantAdminService admin, UserAccessService access,
                                                 ObjectMapper json, JdbcTemplate jdbc) {
        this.admin = admin; this.access = access; this.json = json; this.jdbc = jdbc;
    }
    public record Proposal(String partnerNumber, String description, String cycle, Long priceCents,
                           LocalDate firstPeriodStart, Integer paymentTermsDays, String billingTiming) {
        public Proposal(String partnerNumber,String description,String cycle,Long priceCents,
                LocalDate firstPeriodStart,Integer paymentTermsDays) {
            this(partnerNumber,description,cycle,priceCents,firstPeriodStart,paymentTermsDays,null);
        }
    }

    @GetMapping
    public Map<String,Object> get(@PathVariable String clientId, Authentication actor,
                                  @RequestHeader(value="X-Role", required=false) String role) {
        String assignment = authorize(clientId, actor, role);
        List<Map<String,Object>> rows = jdbc.queryForList("""
                SELECT revision_id AS revisionId, partner_number AS partnerNumber, description, cycle,
                       price_cents AS priceCents, first_period_start AS firstPeriodStart,
                       payment_terms_days AS paymentTermsDays, billing_timing AS billingTiming, created_by AS createdBy
                  FROM reseller_recurring_billing_proposal
                 WHERE assignment_id = ? AND client_tenant_id = ? ORDER BY revision_id DESC LIMIT 1
                """, assignment, clientId);
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("status", rows.isEmpty() ? "NOT_CONFIGURED" : "DRAFT_CONFIGURATION");
        result.put("advanceAvailable", retailAdvanceEnabled);
        if (!rows.isEmpty()) result.put("proposal", rows.get(0));
        return result;
    }

    @PostMapping
    @Transactional
    public Map<String,Object> save(@PathVariable String clientId, Authentication actor,
                                   @RequestHeader(value="X-Role", required=false) String role,
                                   @RequestBody Proposal request) {
        String assignment = authorize(clientId, actor, role);
        lockClient(clientId);
        if (jdbc.queryForObject("SELECT COUNT(*) FROM reseller_recurring_billing_agreement WHERE client_tenant_id = ?", Integer.class, clientId) > 0)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Approved agreement amendments are not yet supported");
        try {
            if (request == null || request.partnerNumber() == null || request.partnerNumber().isBlank()
                    || request.partnerNumber().length() > 20)
                throw new IllegalArgumentException("A local customer partner number is required");
            String number = request.partnerNumber().trim();
            ResellerRecurringBillingTerms terms = new ResellerRecurringBillingTerms(request.description(),
                    request.cycle(), request.priceCents(), request.firstPeriodStart(), request.paymentTermsDays(), request.billingTiming());
            if (terms.advance() && !retailAdvanceEnabled) throw new IllegalArgumentException("Retail advance billing disabled");
            List<String> partners = jdbc.queryForList("""
                    SELECT DISTINCT partner_id FROM partner_view WHERE partner_no = ? AND partner_role = 'CUSTOMER'
                    """, String.class, number);
            if (partners.size() != 1) throw new IllegalArgumentException("Select an existing customer in the reseller ERP");
            jdbc.update("""
                    INSERT INTO reseller_recurring_billing_proposal
                    (assignment_id, client_tenant_id, partner_id, partner_number, description, cycle,
                     price_cents, first_period_start, payment_terms_days, billing_timing, created_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, assignment, clientId, partners.get(0), number, terms.description(), terms.cycle(),
                    terms.priceCents(), terms.firstPeriodStart(), terms.paymentTermsDays(), terms.billingTiming(), actor.getName());
            return Map.of("status", "DRAFT_CONFIGURATION", "periodStart", terms.firstPeriodStart(),
                    "periodEnd", terms.periodEnd(), "illustrativeInvoiceDate", terms.period(0).invoiceDate(), "billingTiming", terms.billingTiming(),
                    "illustrativeDueDate", terms.previewDueDate(), "priceBeforeTaxCents", terms.priceCents(),
                    "currency", "ZAR");
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
    }

    public record MappingReview(String productCode, String evidenceReference) {}

    /** Independent human verification of an immutable proposal, not contract activation. */
    @PostMapping("/proposals/{revisionId}/verify-mapping")
    @Transactional
    public Map<String,Object> verifyMapping(@PathVariable String clientId, @PathVariable long revisionId,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role,
            @RequestBody MappingReview review) {
        String assignment = authorize(clientId, actor, role);
        if (!access.hasPermission("reseller-recurring-billing-verify", role)) throw forbidden();
        lockClient(clientId);
        if (review == null || review.productCode() == null || review.productCode().isBlank()
                || review.productCode().length() > 100 || review.evidenceReference() == null
                || review.evidenceReference().isBlank() || review.evidenceReference().length() > 255)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Product code and customer mapping evidence reference required");
        // Insert from authoritative local rows, never accept a partner ID or price from the reviewer.
        // A unique revision key prevents two independent reviews from replacing one another.
        int inserted;
        try {
            inserted = jdbc.update("""
                INSERT INTO reseller_recurring_billing_mapping_review
                    (revision_id, assignment_id, client_tenant_id, partner_id, product_id,
                     evidence_reference, verified_by)
                SELECT p.revision_id, p.assignment_id, p.client_tenant_id, p.partner_id, prod.id, ?, ?
                  FROM reseller_recurring_billing_proposal p
                  JOIN product prod ON prod.code = ? AND prod.available_for_sale = TRUE
                 WHERE p.revision_id = ? AND p.assignment_id = ? AND p.client_tenant_id = ?
                   AND LOWER(TRIM(p.created_by)) <> LOWER(TRIM(?))
                   AND (prod.valid_from IS NULL OR prod.valid_from <= ?)
                   AND (prod.valid_to IS NULL OR prod.valid_to >= ?)
                   AND EXISTS (SELECT 1 FROM partner_view pv WHERE pv.partner_id = p.partner_id
                       AND pv.partner_no = p.partner_number AND pv.partner_role = 'CUSTOMER')
                   AND NOT EXISTS (SELECT 1 FROM reseller_recurring_billing_proposal newer
                       WHERE newer.assignment_id = p.assignment_id AND newer.client_tenant_id = p.client_tenant_id
                         AND newer.revision_id > p.revision_id)
                """, review.evidenceReference().trim(), actor.getName(), review.productCode().trim(),
                    revisionId, assignment, clientId, actor.getName(),
                    LocalDate.now(ZoneId.of("Africa/Johannesburg")), LocalDate.now(ZoneId.of("Africa/Johannesburg")));
        } catch (org.springframework.dao.DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Proposal already reviewed");
        }
        if (inserted != 1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Latest proposal, independent reviewer, current customer and saleable product required");
        return Map.of("revisionId", revisionId, "status", "MAPPING_REVIEWED_NOT_ACTIVE");
    }

    @GetMapping("/mapping-review")
    public Map<String,Object> mappingReview(@PathVariable String clientId, Authentication actor,
            @RequestHeader(value="X-Role", required=false) String role) {
        String assignment = authorize(clientId, actor, role);
        List<Map<String,Object>> rows = jdbc.queryForList("""
            SELECT p.revision_id AS revisionId, p.partner_number AS partnerNumber,
                   p.description, p.cycle, p.price_cents AS priceCents,
                   p.first_period_start AS firstPeriodStart, p.payment_terms_days AS paymentTermsDays, p.billing_timing AS billingTiming,
                   p.created_by AS createdBy, r.product_id AS productId, r.partner_id AS partnerId,
                   r.evidence_reference AS evidenceReference, r.verified_by AS verifiedBy,
                   r.verified_at AS verifiedAt
              FROM reseller_recurring_billing_proposal p
              LEFT JOIN reseller_recurring_billing_mapping_review r ON r.revision_id = p.revision_id
             WHERE p.assignment_id = ? AND p.client_tenant_id = ?
             ORDER BY p.revision_id DESC LIMIT 1
            """, assignment, clientId);
        if (rows.isEmpty()) return Map.of("status", "NOT_CONFIGURED");
        Map<String,Object> result = new LinkedHashMap<>(rows.get(0));
        result.put("status", result.get("verifiedBy") == null ? "REVIEW_REQUIRED" : "MAPPING_REVIEWED_NOT_ACTIVE");
        return result;
    }

    public record VatPreviewRequest(Integer periodIndex, String taxTreatment) {}
    private record PreviewProposal(ResellerRecurringBillingTerms terms, String productId) {}
    private record VatPolicy(String id, boolean registered, String defaultPricingMethod, BigDecimal standardRate) {}

    /** Calculation only: no invoice number, invoice, ledger entry, activation or Xero message. */
    @PostMapping("/proposals/{revisionId}/vat-preview")
    public Map<String,Object> vatPreview(@PathVariable String clientId, @PathVariable long revisionId,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role,
            @RequestBody VatPreviewRequest request) {
        return calculatePreview(clientId, revisionId, actor, role, request, null);
    }

    private Map<String,Object> calculatePreview(String clientId, long revisionId, Authentication actor, String role,
            VatPreviewRequest request, LocalDate actualDate) {
        String assignment = authorize(clientId, actor, role);
        return calculateAuthorizedPreview(clientId, assignment, revisionId, request, actualDate);
    }

    private Map<String,Object> calculateAuthorizedPreview(String clientId, String assignment, long revisionId,
            VatPreviewRequest request, LocalDate actualDate) {
        if (request == null || request.periodIndex() == null || request.taxTreatment() == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Period index and explicit tax treatment required");
        XeroVatCalculation.TaxTreatment treatment;
        try {
            treatment = XeroVatCalculation.TaxTreatment.valueOf(request.taxTreatment());
            if (request.periodIndex() < 0 || request.periodIndex() > 1200)
                throw new IllegalArgumentException("Period index out of range");
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid period index or tax treatment");
        }
        // Read a single latest, reviewed revision. No caller-supplied prices or customer IDs.
        List<PreviewProposal> proposals = jdbc.query("""
            SELECT p.description, p.cycle, p.price_cents, p.first_period_start,
                   p.payment_terms_days, p.billing_timing, r.product_id
              FROM reseller_recurring_billing_proposal p
              JOIN reseller_recurring_billing_mapping_review r ON r.revision_id = p.revision_id
                   AND r.assignment_id = p.assignment_id AND r.client_tenant_id = p.client_tenant_id
                   AND r.partner_id = p.partner_id
             WHERE p.revision_id = ? AND p.assignment_id = ? AND p.client_tenant_id = ?
               AND NOT EXISTS (SELECT 1 FROM reseller_recurring_billing_proposal newer
                   WHERE newer.assignment_id = p.assignment_id AND newer.client_tenant_id = p.client_tenant_id
                     AND newer.revision_id > p.revision_id)
               AND EXISTS (SELECT 1 FROM partner_view pv WHERE pv.partner_id = p.partner_id
                   AND pv.partner_no = p.partner_number AND pv.partner_role = 'CUSTOMER')
            """, (rs, i) -> new PreviewProposal(new ResellerRecurringBillingTerms(rs.getString("description"),
                    rs.getString("cycle"), rs.getLong("price_cents"), rs.getObject("first_period_start", LocalDate.class),
                    rs.getInt("payment_terms_days"), rs.getString("billing_timing")), rs.getString("product_id")), revisionId, assignment, clientId);
        if (proposals.size() != 1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Latest independently reviewed customer mapping required");
        PreviewProposal proposal = proposals.get(0);
        ResellerRecurringBillingTerms.BillingPeriod period = proposal.terms().period(request.periodIndex());
        // Approved prices are immutable and selected by service-period boundary, not issuance date.
        var approvedPrices = jdbc.query("""
            SELECT effective_period_index,effective_from,price_cents FROM reseller_recurring_billing_price_change
            WHERE revision_id=? AND status='APPROVED' AND effective_period_index<=?
            ORDER BY effective_period_index DESC LIMIT 2
            """, (rs,i) -> new PriceSlice(rs.getInt(1),rs.getObject(2,LocalDate.class),rs.getLong(3)),revisionId,request.periodIndex());
        long effectivePrice = proposal.terms().priceCents();
        String prorationNote = null;
        if (!approvedPrices.isEmpty()) {
            var latest=approvedPrices.get(0);
            var approvedPeriod=proposal.terms().period(latest.index());
            if (latest.date()==null || latest.date().isBefore(approvedPeriod.start()) || latest.date().isAfter(approvedPeriod.end())
                    || (proposal.terms().advance() && !latest.date().equals(approvedPeriod.start())))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Invalid approved price effective date");
            effectivePrice=latest.cents();
            if (latest.index()==request.periodIndex()) {
                long previous=approvedPrices.size()==2?approvedPrices.get(1).cents():proposal.terms().priceCents();
                var breakdown=RecurringProrationRules.breakdown(period,latest.date(),previous,latest.cents());
                effectivePrice=breakdown.netCents();
                prorationNote=breakdown.invoiceNote();
            }
        }
        LocalDate invoiceDate = actualDate == null ? period.invoiceDate() : actualDate;
        Integer products = jdbc.queryForObject("""
            SELECT COUNT(*) FROM product WHERE id = ? AND available_for_sale = TRUE
                AND (valid_from IS NULL OR valid_from <= ?)
                AND (valid_to IS NULL OR valid_to >= ?)
            """, Integer.class, proposal.productId(), invoiceDate, invoiceDate);
        if (products == null || products != 1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Reviewed product is not saleable on the indicative invoice date");
        List<VatPolicy> policies = jdbc.query("""
            SELECT id, vat_registered, default_pricing_method, standard_rate_percent FROM tenant_vat_policy
             WHERE effective_from <= ? AND (effective_to IS NULL OR effective_to >= ?)
            """, (rs, i) -> new VatPolicy(rs.getString("id"), rs.getBoolean("vat_registered"),
                rs.getString("default_pricing_method"), rs.getBigDecimal("standard_rate_percent")), invoiceDate, invoiceDate);
        if (policies.size() != 1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Exactly one effective tenant VAT policy is required for the indicative invoice date");
        VatPolicy policy = policies.get(0);
        if ((policy.registered() && policy.standardRate() == null)
                || (!policy.registered() && policy.standardRate() != null && policy.standardRate().signum() != 0))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Effective tenant VAT policy is incomplete or inconsistent");
        BigDecimal standardRate = policy.standardRate() == null ? BigDecimal.ZERO : policy.standardRate();
        XeroVatCalculation.Result amounts;
        try {
            // Phase 4 prices are expressly before tax, not tenant default inclusive prices.
            // The chosen tax treatment is a scenario, not an approved tax classification.
            amounts = XeroVatCalculation.calculate(BigDecimal.valueOf(effectivePrice, 2),
                    standardRate, XeroVatCalculation.PricingMethod.EXCLUSIVE, treatment, policy.registered());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage());
        }
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("status", "INDICATIVE_PREVIEW_ONLY");
        result.put("revisionId", revisionId);
        result.put("periodIndex", request.periodIndex());
        result.put("billingTiming", proposal.terms().billingTiming());
        result.put("periodStart", period.start());
        result.put("periodEnd", period.end());
        result.put("illustrativeInvoiceDate", invoiceDate);
        result.put("illustrativeDueDate", invoiceDate.plusDays(proposal.terms().paymentTermsDays()));
        result.put("currency", "ZAR");
        result.put("netCents", amounts.net().movePointRight(2).longValueExact());
        if (prorationNote != null) result.put("prorationNote", prorationNote);
        result.put("taxCents", amounts.tax().movePointRight(2).longValueExact());
        result.put("totalCents", amounts.gross().movePointRight(2).longValueExact());
        result.put("vatRatePercent", amounts.ratePercent());
        result.put("taxTreatment", treatment.name());
        result.put("vatRegistered", policy.registered());
        result.put("vatPolicyId", policy.id());
        result.put("pricingMethod", "EXCLUSIVE");
        result.put("tenantDefaultPricingMethod", policy.defaultPricingMethod());
        return result;
    }

    // A tenant-local client mutex serializes proposal, mapping and agreement writes.
    // No remote assignment lock is implied; posting remains disabled.
    private void lockClient(String clientId) {
        jdbc.update("""
            INSERT INTO reseller_recurring_billing_client_lock(client_tenant_id) VALUES (?)
            ON DUPLICATE KEY UPDATE client_tenant_id = client_tenant_id
            """, clientId);
        jdbc.queryForObject("SELECT client_tenant_id FROM reseller_recurring_billing_client_lock WHERE client_tenant_id = ? FOR UPDATE",
                String.class, clientId);
    }

    public record AgreementApproval(String taxTreatment, String evidenceReference) {}

    @PostMapping("/proposals/{revisionId}/approve-agreement")
    @Transactional
    public Map<String,Object> approveAgreement(@PathVariable String clientId, @PathVariable long revisionId,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role,
            @RequestBody AgreementApproval request) {
        String assignment = authorize(clientId, actor, role);
        if (!access.hasPermission("reseller-recurring-billing-approve", role)) throw forbidden();
        if (request == null || request.evidenceReference() == null || request.evidenceReference().isBlank()
                || request.evidenceReference().length() > 255 || request.taxTreatment() == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Agreement approval evidence and tax treatment required");
        lockClient(clientId);
        // Approver must be independent of both proposal author and mapping reviewer.
        List<Map<String,Object>> eligible = jdbc.queryForList("""
            SELECT p.first_period_start AS startDate
            FROM reseller_recurring_billing_proposal p
            JOIN reseller_recurring_billing_mapping_review r ON r.revision_id = p.revision_id
                AND r.assignment_id = p.assignment_id AND r.client_tenant_id = p.client_tenant_id
                AND r.partner_id = p.partner_id
            WHERE p.revision_id = ? AND p.assignment_id = ? AND p.client_tenant_id = ?
                AND LOWER(TRIM(p.created_by)) <> LOWER(TRIM(?))
                AND LOWER(TRIM(r.verified_by)) <> LOWER(TRIM(?))
            """, revisionId, assignment, clientId, actor.getName(), actor.getName());
        if (eligible.size() != 1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Independent agreement approver required");
        // Reuse latest-revision, product, customer and effective VAT validation.
        Map<String,Object> preview = vatPreview(clientId, revisionId, actor, role,
                new VatPreviewRequest(0, request.taxTreatment()));
        requireRetailAdvance(clientId, assignment, actor, role, false, preview);
        LocalDate start = (LocalDate) preview.get("periodStart");
        if (start.isBefore(LocalDate.now(ZoneId.of("Africa/Johannesburg"))))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Historical agreement start requires a separate migration process");
        try {
            jdbc.update("""
                INSERT INTO reseller_recurring_billing_agreement
                    (revision_id, assignment_id, client_tenant_id, effective_from, tax_treatment,
                     evidence_reference, approved_by)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, revisionId, assignment, clientId, start, preview.get("taxTreatment"),
                    request.evidenceReference().trim(), actor.getName());
        } catch (org.springframework.dao.DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Client already has an approved agreement; amendment workflow not yet available");
        }
        return Map.of("revisionId", revisionId, "status", "APPROVED_POSTING_DISABLED", "effectiveFrom", start);
    }

    @GetMapping("/agreement")
    public Map<String,Object> agreement(@PathVariable String clientId, Authentication actor,
            @RequestHeader(value="X-Role", required=false) String role) {
        String assignment = authorize(clientId, actor, role);
        List<Map<String,Object>> rows = jdbc.queryForList("""
            SELECT a.revision_id AS revisionId, a.effective_from AS effectiveFrom, a.tax_treatment AS taxTreatment,
                   a.approved_by AS approvedBy, a.approved_at AS approvedAt, a.status, a.lifecycle_state AS lifecycleState,
                   a.auto_draft_enabled AS autoDraftEnabled, a.auto_draft_changed_by AS autoDraftChangedBy,
                   a.auto_draft_changed_at AS autoDraftChangedAt, p.billing_timing AS billingTiming
            FROM reseller_recurring_billing_agreement a
            JOIN reseller_recurring_billing_proposal p ON p.revision_id=a.revision_id
            WHERE a.client_tenant_id = ? AND a.assignment_id = ?
            """, clientId, assignment);
        Map<String,Object> result = rows.isEmpty() ? new LinkedHashMap<>(Map.of("status", "NOT_APPROVED"))
                : new LinkedHashMap<>(rows.get(0));
        Object autoDraftFlag = result.get("autoDraftEnabled");
        result.put("autoDraftEnabled", Boolean.TRUE.equals(autoDraftFlag)
                || (autoDraftFlag instanceof Number n && n.intValue()==1));
        boolean advance = "ADVANCE_FIXED".equals(result.get("billingTiming"));
        boolean timingEnabled = !advance || retailAdvanceEnabled;
        result.put("advanceAvailable", retailAdvanceEnabled);
        result.put("autoDraftAvailable", !advance && autoDraftAvailable());
        result.put("autoDraftConfigurationAllowed", access.hasPermission("reseller-recurring-billing-approve", role)
                && access.hasPermission("reseller-recurring-billing-create-draft", role));
        result.put("lifecycleAvailable", lifecycleAvailable());
        result.put("draftCreationAllowed", timingEnabled && draftEnabled && "ACTIVE".equals(result.get("lifecycleState")) && access.hasPermission("reseller-recurring-billing-create-draft", role));
        if (!rows.isEmpty()) {
            List<Map<String,Object>> last = jdbc.queryForList("""
                SELECT period_index AS periodIndex, invoice_id AS invoiceId, status, local_issued_at AS localIssuedAt, actual_invoice_date AS actualInvoiceDate, actual_due_date AS actualDueDate
                FROM reseller_recurring_billing_period WHERE revision_id = ? AND status = 'LOCAL_ISSUED'
                ORDER BY period_index DESC LIMIT 1
                """, rows.get(0).get("revisionId"));
            if (!last.isEmpty()) result.put("lastLocalIssue", last.get(0));
            List<Map<String,Object>> pending = jdbc.queryForList("""
                SELECT period_index AS periodIndex, period_start AS periodStart, period_end AS periodEnd,
                    invoice_date AS invoiceDate, due_date AS dueDate, net_cents AS netCents,
                    tax_cents AS taxCents, total_cents AS totalCents, status, invoice_id AS invoiceId
                FROM reseller_recurring_billing_period WHERE revision_id=?
                    AND status IN ('PREPARED_NOT_POSTED','DRAFT_CREATED') ORDER BY period_index LIMIT 1
                """, rows.get(0).get("revisionId"));
            if (!pending.isEmpty()) result.put("pendingPeriod", pending.get(0));
        }
        result.put("localIssueAllowed", timingEnabled && draftEnabled && localIssueEnabled && access.hasPermission("reseller-recurring-billing-issue-local", role));
        result.put("issuanceBusinessDate", LocalDate.now(ZoneId.of("Africa/Johannesburg")));
        result.put("historicalIssueAllowed", catchupAllowed());
        boolean xeroTestAllowed = recurringXero != null && access.hasPermission("reseller-recurring-billing-xero-test", role)
                && recurringXero.available();
        result.put("xeroTestAllowed", xeroTestAllowed);
        result.put("emailTestAllowed", xeroTestAllowed && recurringEmail != null && recurringEmail.available()
                && access.hasPermission("reseller-recurring-billing-email-test", role));
        result.put("recipientReviewAllowed", xeroTestAllowed && readiness != null && readiness.available()
                && access.hasPermission("reseller-recurring-billing-recipient-review", role));
        result.put("paymentPreviewAllowed", xeroTestAllowed && readiness != null && readiness.available()
                && access.hasPermission("reseller-recurring-billing-payment-preview", role)
                && access.hasPermission("bank-deposit-reconcile", role) && access.hasWorkcentreAccess("bank-transactions",role));
        result.put("paymentCaptureAllowed", Boolean.TRUE.equals(result.get("paymentPreviewAllowed"))
                && recurringPayments != null && recurringPayments.available(role));
        result.put("xeroPaymentTestAllowed", Boolean.TRUE.equals(result.get("paymentCaptureAllowed")) && recurringXeroPayments.available(role));
        if (xeroTestAllowed && !rows.isEmpty()) {
            result.put("xeroEligiblePeriods", jdbc.queryForList("""
                SELECT l.period_index AS periodIndex, l.invoice_id AS invoiceId,
                       l.period_start AS periodStart, l.period_end AS periodEnd, l.actual_invoice_date AS invoiceDate,
                       COALESCE(x.status, 'NOT_RESERVED') AS xeroStatus
                  FROM reseller_recurring_billing_period l
                  LEFT JOIN reseller_recurring_billing_xero_post x ON x.invoice_id=l.invoice_id
                 WHERE l.revision_id=? AND l.status='LOCAL_ISSUED' AND l.tax_treatment='STANDARD'
                   AND l.actual_invoice_date=l.invoice_date AND l.actual_due_date=l.due_date
                 ORDER BY l.period_index DESC LIMIT 1201
                """, rows.get(0).get("revisionId")));
        }
        return result;
    }

    private boolean catchupAllowed() {
        return za.co.mawa.bes.service.RecurringIssueDates.allowed(catchupTenants, TenantContext.getCurrentTenant());
    }

    private boolean autoDraftAvailable() {
        return draftEnabled && autoDraftEnabled && environment != null
                && za.co.mawa.bes.service.RecurringAutoDraftRules.enabled(environment.getActiveProfiles(),
                        autoDraftTenant, TenantContext.getCurrentTenant());
    }

    @org.springframework.beans.factory.annotation.Value("${mawa.recurring-billing.retail-price-change-test-enabled:false}")
    private boolean priceChangeEnabled;
    @org.springframework.beans.factory.annotation.Value("${mawa.recurring-billing.retail-price-change-test-tenant:}")
    private String priceChangeTenant = "";

    private boolean priceChangeAvailable() {
        return priceChangeEnabled && environment != null
                && za.co.mawa.bes.service.RecurringAutoDraftRules.enabled(environment.getActiveProfiles(),
                    priceChangeTenant, TenantContext.getCurrentTenant());
    }

    private record PriceSlice(int index, LocalDate date, long cents) {}
    @org.springframework.beans.factory.annotation.Value("${mawa.recurring-billing.retail-proration-test-enabled:false}")
    private boolean prorationEnabled;
    public record PriceChange(long revisionId, int periodIndex, Long priceCents, String evidenceReference, LocalDate effectiveFrom) {
        public PriceChange(long revisionId,int periodIndex,Long priceCents,String evidenceReference) {
            this(revisionId,periodIndex,priceCents,evidenceReference,null);
        }
    }
    public record PriceApproval(long revisionId, long changeId, String evidenceReference) {}

    private String priceEvidence(String value) {
        if (value == null || value.isBlank() || value.length() > 255)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Price change evidence required");
        return value.trim();
    }

    private ResellerRecurringBillingTerms priceChangeTerms(String clientId, String assignment, long revision) {
        var rows = jdbc.query("""
            SELECT p.description,p.cycle,p.price_cents,p.first_period_start,p.payment_terms_days,p.billing_timing
            FROM reseller_recurring_billing_agreement a
            JOIN reseller_recurring_billing_proposal p ON p.revision_id=a.revision_id
            WHERE a.client_tenant_id=? AND a.assignment_id=? AND a.revision_id=?
              AND a.status='APPROVED_POSTING_DISABLED' AND a.lifecycle_state='ACTIVE' FOR UPDATE
            """, (rs,i) -> new ResellerRecurringBillingTerms(rs.getString(1),rs.getString(2),rs.getLong(3),
                rs.getObject(4,LocalDate.class),rs.getInt(5),rs.getString(6)),clientId,assignment,revision);
        if (rows.size()!=1) throw new ResponseStatusException(HttpStatus.CONFLICT,"Current approved agreement required");
        return rows.get(0);
    }

    private LocalDate validatePriceBoundary(ResellerRecurringBillingTerms terms, long revision, int index, Long price, LocalDate effectiveFrom) {
        var existing = jdbc.queryForList("SELECT period_index FROM reseller_recurring_billing_period WHERE revision_id=? FOR UPDATE", Integer.class,revision);
        var approved = jdbc.queryForList("SELECT effective_period_index FROM reseller_recurring_billing_price_change WHERE revision_id=? AND status='APPROVED' FOR UPDATE",Integer.class,revision);
        try {
            return za.co.mawa.bes.service.RecurringProrationRules.validate(terms,index,price,effectiveFrom,
                LocalDate.now(ZoneId.of("Africa/Johannesburg")),existing,approved,prorationEnabled);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,ex.getMessage());
        }
    }

    @GetMapping("/agreement/price-changes")
    public Map<String,Object> priceChanges(@PathVariable String clientId, Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role) {
        String assignment=authorize(clientId,actor,role);
        var current = operationalAgreement(clientId,assignment);
        return Map.of("available",priceChangeAvailable(),"prorationAvailable",priceChangeAvailable() && prorationEnabled
                && current!=null && !current.terms().advance(),"changes",jdbc.queryForList("""
            SELECT c.id AS changeId,c.revision_id AS revisionId,c.effective_period_index AS periodIndex,
                   c.effective_from AS effectiveFrom,c.price_cents AS priceCents,c.status,
                   c.proposed_by AS proposedBy,c.proposed_at AS proposedAt,c.proposal_evidence AS proposalEvidence,
                   c.approved_by AS approvedBy,c.approved_at AS approvedAt,c.approval_evidence AS approvalEvidence
            FROM reseller_recurring_billing_price_change c JOIN reseller_recurring_billing_agreement a ON a.revision_id=c.revision_id
            WHERE a.client_tenant_id=? AND a.assignment_id=? ORDER BY c.effective_period_index,c.id
            """,clientId,assignment));
    }

    @PostMapping("/agreement/price-changes")
    @Transactional
    public Map<String,Object> proposePriceChange(@PathVariable String clientId,Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role,@RequestBody PriceChange request) {
        String assignment=authorize(clientId,actor,role);
        if (!priceChangeAvailable()) throw forbidden();
        if (request==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Price change required");
        String evidence=priceEvidence(request.evidenceReference());
        assertSharedTenantTransaction();
        lockClient(clientId);
        var terms=priceChangeTerms(clientId,assignment,request.revisionId());
        LocalDate start=validatePriceBoundary(terms,request.revisionId(),request.periodIndex(),request.priceCents(),request.effectiveFrom());
        if (!assignment.equals(authorize(clientId,actor,role,start))) throw forbidden();
        try {
            jdbc.update("""
                INSERT INTO reseller_recurring_billing_price_change(revision_id,effective_period_index,effective_from,price_cents,proposed_by,proposal_evidence)
                VALUES (?,?,?,?,?,?)
                """,request.revisionId(),request.periodIndex(),start,request.priceCents(),actor.getName(),evidence);
        } catch (org.springframework.dao.DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Price change already exists at this boundary; reload history");
        }
        return Map.of("status","PROPOSED","effectiveFrom",start,"periodIndex",request.periodIndex());
    }

    @PostMapping("/agreement/price-changes/approve")
    @Transactional
    public Map<String,Object> approvePriceChange(@PathVariable String clientId,Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role,@RequestBody PriceApproval request) {
        String assignment=authorize(clientId,actor,role);
        if (!priceChangeAvailable() || !access.hasPermission("reseller-recurring-billing-approve",role)) throw forbidden();
        if (request==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Price approval required");
        String evidence=priceEvidence(request.evidenceReference());
        assertSharedTenantTransaction();
        lockClient(clientId);
        var terms=priceChangeTerms(clientId,assignment,request.revisionId());
        var rows=jdbc.queryForList("SELECT * FROM reseller_recurring_billing_price_change WHERE id=? AND revision_id=? FOR UPDATE",request.changeId(),request.revisionId());
        if (rows.size()!=1) throw new ResponseStatusException(HttpStatus.CONFLICT,"Price proposal not found");
        var row=rows.get(0);
        if (actor.getName().trim().equalsIgnoreCase(row.get("proposed_by").toString().trim())) throw forbidden();
        if ("APPROVED".equals(row.get("status"))) return Map.of("status","APPROVED","changeId",request.changeId());
        if (!"PROPOSED".equals(row.get("status"))) throw new ResponseStatusException(HttpStatus.CONFLICT,"Price proposal not pending");
        int index=((Number)row.get("effective_period_index")).intValue();
        LocalDate start=validatePriceBoundary(terms,request.revisionId(),index,((Number)row.get("price_cents")).longValue(),LocalDate.parse(row.get("effective_from").toString()));
        if (!start.toString().equals(row.get("effective_from").toString()) || !assignment.equals(authorize(clientId,actor,role,start))) throw forbidden();
        if (jdbc.update("""
            UPDATE reseller_recurring_billing_price_change SET status='APPROVED',approved_by=?,approved_at=CURRENT_TIMESTAMP,approval_evidence=?
            WHERE id=? AND revision_id=? AND status='PROPOSED'
            """,actor.getName(),evidence,request.changeId(),request.revisionId())!=1) throw new IllegalStateException("Price approval conflict");
        return Map.of("status","APPROVED","changeId",request.changeId(),"effectiveFrom",start);
    }

    @org.springframework.beans.factory.annotation.Value("${mawa.recurring-billing.retail.lifecycle-test-enabled:false}")
    private boolean lifecycleEnabled;
    @org.springframework.beans.factory.annotation.Value("${mawa.recurring-billing.retail.lifecycle-test-tenant:}")
    private String lifecycleTenant = "";

    private boolean lifecycleAvailable() {
        return lifecycleEnabled && environment != null
            && za.co.mawa.bes.service.RecurringAutoDraftRules.enabled(environment.getActiveProfiles(),
                lifecycleTenant, TenantContext.getCurrentTenant());
    }

    public record LifecycleRequest(long revisionId, String action, String evidenceReference) {}
    public record LifecycleApproval(long revisionId, long requestId, String evidenceReference) {}

    private String lockedLifecycle(String client, String assignment, long revision) {
        var rows=jdbc.queryForList("""
            SELECT lifecycle_state FROM reseller_recurring_billing_agreement
            WHERE client_tenant_id=? AND assignment_id=? AND revision_id=?
              AND status='APPROVED_POSTING_DISABLED' FOR UPDATE
            """,String.class,client,assignment,revision);
        if (rows.size()!=1) throw new ResponseStatusException(HttpStatus.CONFLICT,"Approved agreement required");
        return rows.get(0);
    }

    @GetMapping("/agreement/lifecycle")
    public Map<String,Object> lifecycleHistory(@PathVariable String clientId, Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role) {
        String assignment=authorize(clientId,actor,role);
        return Map.of("available",lifecycleAvailable(),"changes",jdbc.queryForList("""
            SELECT c.id AS requestId,c.revision_id AS revisionId,c.from_state AS fromState,c.to_state AS toState,
                c.status,c.proposed_by AS proposedBy,c.proposed_at AS proposedAt,c.proposal_evidence AS proposalEvidence,
                c.approved_by AS approvedBy,c.approved_at AS approvedAt,c.approval_evidence AS approvalEvidence,
                c.withdrawn_by AS withdrawnBy,c.withdrawn_at AS withdrawnAt,c.withdrawal_evidence AS withdrawalEvidence
            FROM reseller_recurring_billing_lifecycle c JOIN reseller_recurring_billing_agreement a ON a.revision_id=c.revision_id
            WHERE a.client_tenant_id=? AND a.assignment_id=? ORDER BY c.id DESC
            """,clientId,assignment));
    }

    @PostMapping("/agreement/lifecycle")
    @Transactional
    public Map<String,Object> proposeLifecycle(@PathVariable String clientId,Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role,@RequestBody LifecycleRequest request) {
        String assignment=authorize(clientId,actor,role);
        if (!lifecycleAvailable() || request==null) throw forbidden();
        String evidence=priceEvidence(request.evidenceReference());
        assertSharedTenantTransaction(); lockClient(clientId);
        String from=lockedLifecycle(clientId,assignment,request.revisionId());
        String to=lifecycleTarget(from,request.action());
        Integer pending=jdbc.queryForObject("SELECT COUNT(*) FROM reseller_recurring_billing_lifecycle WHERE revision_id=? AND status='PROPOSED'",Integer.class,request.revisionId());
        if (pending==null || pending!=0) throw new ResponseStatusException(HttpStatus.CONFLICT,"Pending lifecycle request exists");
        jdbc.update("""
            INSERT INTO reseller_recurring_billing_lifecycle(revision_id,from_state,to_state,proposed_by,proposal_evidence)
            VALUES (?,?,?,?,?)
            """,request.revisionId(),from,to,actor.getName(),evidence);
        return Map.of("status","PROPOSED","fromState",from,"toState",to);
    }

    private String lifecycleTarget(String from,String action) {
        try { return za.co.mawa.bes.service.RecurringLifecycleRules.target(from,action); }
        catch (IllegalArgumentException ex) { throw new ResponseStatusException(HttpStatus.CONFLICT,ex.getMessage()); }
    }

    @PostMapping("/agreement/lifecycle/approve")
    @Transactional
    public Map<String,Object> approveLifecycle(@PathVariable String clientId,Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role,@RequestBody LifecycleApproval request) {
        String assignment=authorize(clientId,actor,role);
        if (!lifecycleAvailable() || request==null || !access.hasPermission("reseller-recurring-billing-approve",role)) throw forbidden();
        String evidence=priceEvidence(request.evidenceReference());
        assertSharedTenantTransaction(); lockClient(clientId);
        String from=lockedLifecycle(clientId,assignment,request.revisionId());
        var rows=jdbc.queryForList("SELECT * FROM reseller_recurring_billing_lifecycle WHERE id=? AND revision_id=? FOR UPDATE",request.requestId(),request.revisionId());
        if (rows.size()!=1) throw new ResponseStatusException(HttpStatus.CONFLICT,"Lifecycle request not found");
        var row=rows.get(0);
        if (actor.getName().trim().equalsIgnoreCase(row.get("proposed_by").toString().trim())) throw forbidden();
        String to=(String)row.get("to_state");
        if ("APPROVED".equals(row.get("status"))) return Map.of("status","APPROVED","lifecycleState",from);
        if (!"PROPOSED".equals(row.get("status")) || !from.equals(row.get("from_state")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Lifecycle request is stale");
        String action=switch(to) {case "SUSPENDED" -> "SUSPEND"; case "ACTIVE" -> "REACTIVATE"; case "CANCELLED" -> "CANCEL"; default -> "";};
        if (!to.equals(lifecycleTarget(from,action))) throw forbidden();
        var ledger=jdbc.queryForList("SELECT period_index,status FROM reseller_recurring_billing_period WHERE revision_id=? ORDER BY period_index FOR UPDATE",request.revisionId());
        int next=0;
        for (var period:ledger) {
            if (((Number)period.get("period_index")).intValue()!=next++ || !"LOCAL_ISSUED".equals(period.get("status")))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Resolve unfinished or inconsistent billing periods first");
        }
        if ("CANCELLED".equals(to)) {
            var terms=jdbc.query("""
                SELECT description,cycle,price_cents,first_period_start,payment_terms_days,billing_timing
                FROM reseller_recurring_billing_proposal WHERE revision_id=? FOR UPDATE
                """,(rs,i)->new ResellerRecurringBillingTerms(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getObject(4,LocalDate.class),rs.getInt(5),rs.getString(6)),request.revisionId());
            if (terms.size()!=1 || !terms.get(0).period(next).start().equals(LocalDate.now(ZoneId.of("Africa/Johannesburg"))))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Cancellation requires the next unbilled service period to start today; no proration or arrears waiver");
        }
        if (jdbc.update("""
            UPDATE reseller_recurring_billing_agreement SET lifecycle_state=?,auto_draft_enabled=FALSE,
                auto_draft_changed_by=?,auto_draft_changed_at=CURRENT_TIMESTAMP
            WHERE revision_id=? AND lifecycle_state=?
            """,to,actor.getName(),request.revisionId(),from)!=1) throw new IllegalStateException("Lifecycle state conflict");
        jdbc.update("""
            INSERT INTO reseller_recurring_billing_auto_draft_audit(revision_id,enabled,changed_by,evidence_reference)
            VALUES (?,FALSE,?,?)
            """,request.revisionId(),actor.getName(),evidence);
        if (jdbc.update("""
            UPDATE reseller_recurring_billing_lifecycle SET status='APPROVED',approved_by=?,approved_at=CURRENT_TIMESTAMP,approval_evidence=?
            WHERE id=? AND revision_id=? AND status='PROPOSED'
            """,actor.getName(),evidence,request.requestId(),request.revisionId())!=1) throw new IllegalStateException("Lifecycle approval conflict");
        return Map.of("status","APPROVED","lifecycleState",to);
    }

    @PostMapping("/agreement/lifecycle/withdraw")
    @Transactional
    public Map<String,Object> withdrawLifecycle(@PathVariable String clientId,Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role,@RequestBody LifecycleApproval request) {
        String assignment=authorize(clientId,actor,role);
        if (!lifecycleAvailable() || request==null) throw forbidden();
        String evidence=priceEvidence(request.evidenceReference());
        assertSharedTenantTransaction(); lockClient(clientId);
        lockedLifecycle(clientId,assignment,request.revisionId());
        if (jdbc.update("""
            UPDATE reseller_recurring_billing_lifecycle SET status='WITHDRAWN',withdrawn_by=?,withdrawn_at=CURRENT_TIMESTAMP,withdrawal_evidence=?
            WHERE id=? AND revision_id=? AND status='PROPOSED' AND proposed_by=?
            """,actor.getName(),evidence,request.requestId(),request.revisionId(),actor.getName())!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Own pending lifecycle request required");
        return Map.of("status","WITHDRAWN","requestId",request.requestId());
    }

    public record AutoDraftSetting(long revisionId, Boolean enabled, String evidenceReference) {}

    /** Employee opt-in/out; never a background or generic invoice permission bypass. */
    @PostMapping("/agreement/auto-draft")
    @Transactional
    public Map<String,Object> setAutoDraft(@PathVariable String clientId, Authentication actor,
            @RequestHeader(value="X-Role", required=false) String role, @RequestBody AutoDraftSetting request) {
        String assignment = authorize(clientId, actor, role);
        if (!access.hasPermission("reseller-recurring-billing-approve", role)
                || !access.hasPermission("reseller-recurring-billing-create-draft", role)
                || request == null || request.enabled() == null || (request.enabled() && !autoDraftAvailable())) throw forbidden();
        String evidence = request.evidenceReference();
        if (evidence == null || evidence.isBlank() || evidence.length() > 255)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Automation evidence required");
        assertSharedTenantTransaction();
        lockClient(clientId);
        if (jdbc.update("""
                UPDATE reseller_recurring_billing_agreement SET auto_draft_enabled=?,
                    auto_draft_changed_by=?, auto_draft_changed_at=CURRENT_TIMESTAMP
                WHERE revision_id=? AND client_tenant_id=? AND assignment_id=? AND status='APPROVED_POSTING_DISABLED' AND (lifecycle_state='ACTIVE' OR ?=FALSE)
                  AND (?=FALSE OR EXISTS (SELECT 1 FROM reseller_recurring_billing_proposal p
                       WHERE p.revision_id=reseller_recurring_billing_agreement.revision_id AND p.billing_timing='ARREARS'))
                """, request.enabled(), actor.getName(), request.revisionId(), clientId, assignment, request.enabled(), request.enabled()) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Approved agreement revision required");
        jdbc.update("""
                INSERT INTO reseller_recurring_billing_auto_draft_audit(revision_id,enabled,changed_by,evidence_reference)
                VALUES (?,?,?,?)
                """, request.revisionId(), request.enabled(), actor.getName(), evidence.trim());
        return Map.of("revisionId", request.revisionId(), "autoDraftEnabled", request.enabled());
    }

    /** Not an HTTP endpoint. Only the scheduler's trusted BGUSER context can enter. */
    @Transactional
    public String processAutomaticDraft(String clientId, long expectedRevision) {
        var actor = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (clientId==null || clientId.isBlank() || clientId.length()>64 || expectedRevision<=0
                || !autoDraftAvailable() || !UserContext.isBackgroundSession() || UserContext.isPlatformSession()
                || UserContext.getHandoffId() != null || UserContext.getSupportGrantId() != null
                || UserContext.isExternalTransactionsBlocked() || actor == null || !actor.isAuthenticated()
                || !"BGUSER".equals(actor.getName()) || !"BGUSER".equals(UserContext.getCurrentUser())
                || UserContext.getCurrentUserId() == null || UserContext.getCurrentUserId().isBlank()
                || !"BACKGROUND".equals(UserContext.getAccessScope())) throw forbidden();
        assertSharedTenantTransaction();
        // Take the client lock before any consistent table read. This matters for MySQL REPEATABLE READ.
        lockClient(clientId);
        Integer identity = jdbc.queryForObject("""
                SELECT COUNT(*) FROM `user` WHERE id=? AND username='BGUSER' AND status='ACTIVE'
                   AND access_scope='BACKGROUND' AND is_system_managed=TRUE AND is_protected=TRUE
                """, Integer.class, UserContext.getCurrentUserId());
        if (identity == null || identity != 1) throw forbidden();
        List<Map<String,Object>> rows = jdbc.queryForList("""
                SELECT a.assignment_id, a.effective_from, p.description, p.cycle, p.price_cents,
                       p.first_period_start, p.payment_terms_days,p.billing_timing
                FROM reseller_recurring_billing_agreement a
                JOIN reseller_recurring_billing_proposal p ON p.revision_id=a.revision_id
                WHERE a.client_tenant_id=? AND a.revision_id=? AND a.auto_draft_enabled=TRUE
                  AND a.status='APPROVED_POSTING_DISABLED' AND a.lifecycle_state='ACTIVE' FOR UPDATE
                """, clientId, expectedRevision);
        if (rows.isEmpty()) return "DISABLED";
        if (rows.size()!=1) throw new IllegalStateException("Ambiguous approved agreement");
        var row=rows.get(0);
        String assignment=(String)row.get("assignment_id");
        List<Map<String,Object>> periods=jdbc.queryForList("""
                SELECT period_index,status,period_start,period_end,invoice_date,due_date FROM reseller_recurring_billing_period
                WHERE revision_id=? ORDER BY period_index FOR UPDATE
                """, expectedRevision);
        var terms=new ResellerRecurringBillingTerms((String)row.get("description"),(String)row.get("cycle"),
                ((Number)row.get("price_cents")).longValue(),LocalDate.parse(row.get("first_period_start").toString()),
                ((Number)row.get("payment_terms_days")).intValue(),(String)row.get("billing_timing"));
        if (terms.advance()) return "DISABLED"; // reviewed-only fixed advance
        var ledger = periods.stream().map(p -> new za.co.mawa.bes.service.RecurringAutoDraftRules.LedgerPeriod(
                ((Number)p.get("period_index")).intValue(), (String)p.get("status"),
                LocalDate.parse(p.get("period_start").toString()), LocalDate.parse(p.get("period_end").toString()),
                LocalDate.parse(p.get("invoice_date").toString()), LocalDate.parse(p.get("due_date").toString()))).toList();
        var decision = za.co.mawa.bes.service.RecurringAutoDraftRules.next(terms, ledger,
                LocalDate.now(ZoneId.of("Africa/Johannesburg")));
        if (!"DUE".equals(decision.status())) return decision.status();
        int index=decision.index();
        var period=terms.period(index);
        if (period.start().isBefore(LocalDate.parse(row.get("effective_from").toString())))
            throw new IllegalStateException("Period predates approved agreement");
        verifyBackgroundAssignment(clientId,assignment,period.start());
        var prepared=prepareAuthorizedPeriod(clientId,assignment,"BGUSER",true,null,null);
        if (!"PREPARED_NOT_POSTED".equals(prepared.get("status"))
                || ((Number)prepared.get("periodIndex")).intValue()!=index)
            throw new IllegalStateException("Unexpected prepared period");
        createAuthorizedDraft(clientId,assignment,index,true,null,null);
        return "DRAFT_CREATED";
    }

    /** Machine-only authoritative assignment read, independent of employee client access. */
    private void verifyBackgroundAssignment(String clientId,String assignment,LocalDate serviceStart) {
        String tenant=TenantContext.getCurrentTenant();
        if (!autoDraftAvailable() || !UserContext.isBackgroundSession() || tenant.equals(clientId)) throw forbidden();
        LocalDate today=LocalDate.now(ZoneId.of("Africa/Johannesburg"));
        try {
            JsonNode profile=json.readTree(admin.getResellerProfile(tenant));
            if (!tenant.equals(profile.path("tenantId").asText()) || !"ACTIVE".equals(profile.path("status").asText())
                    || !profile.path("mayInvoiceClients").asBoolean(false)
                    || profile.path("agreementStartDate").asText("").isBlank()
                    || !valid(profile,"agreementStartDate","agreementEndDate",serviceStart)
                    || !valid(profile,"agreementStartDate","agreementEndDate",today)) throw forbidden();
            JsonNode assignments=json.readTree(admin.getResellerAssignments(tenant));
            if (!assignments.isArray()) throw forbidden();
            int matches=0;
            for (JsonNode a:assignments) {
                if (tenant.equals(a.path("resellerTenantId").asText()) && clientId.equals(a.path("clientTenantId").asText())
                        && "ACTIVE".equals(a.path("status").asText()) && "ACTIVE".equals(a.path("clientTenantStatus").asText())
                        && "RESELLER_TO_CLIENT".equals(a.path("billingResponsibility").asText())
                        && a.path("primaryReseller").asBoolean(false) && valid(a,"validFrom","validTo",today)) {
                    if (!assignment.equals(a.path("id").asText()) || a.path("validFrom").asText("").isBlank()
                            || !valid(a,"validFrom","validTo",serviceStart)) throw forbidden();
                    matches++;
                }
            }
            if (matches!=1) throw forbidden();
        } catch (ResponseStatusException ex) { throw ex; }
        catch (Exception ex) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Unable to verify automatic billing eligibility"); }
    }

    private record OperationalAgreement(long revision, String lifecycle, boolean automatic,
            String treatment, ResellerRecurringBillingTerms terms) {}
    private OperationalAgreement operationalAgreement(String client,String assignment) {
        var rows=jdbc.query("""
            SELECT a.revision_id,a.lifecycle_state,a.auto_draft_enabled,a.tax_treatment,
              p.description,p.cycle,p.price_cents,p.first_period_start,p.payment_terms_days,p.billing_timing
            FROM reseller_recurring_billing_agreement a JOIN reseller_recurring_billing_proposal p
              ON p.revision_id=a.revision_id
            WHERE a.client_tenant_id=? AND a.assignment_id=? AND a.status='APPROVED_POSTING_DISABLED'
            """,(rs,i)->new OperationalAgreement(rs.getLong(1),rs.getString(2),rs.getBoolean(3),rs.getString(4),
                new ResellerRecurringBillingTerms(rs.getString(5),rs.getString(6),rs.getLong(7),
                    rs.getObject(8,LocalDate.class),rs.getInt(9),rs.getString(10))),client,assignment);
        if (rows.size()>1) throw new IllegalStateException("Ambiguous agreement");
        return rows.isEmpty()?null:rows.get(0);
    }
    private za.co.mawa.bes.service.RecurringAutoDraftRules.Decision operationalDecision(OperationalAgreement a,LocalDate today) {
        var ledger=jdbc.query("""
            SELECT period_index,status,period_start,period_end,invoice_date,due_date
            FROM reseller_recurring_billing_period WHERE revision_id=? ORDER BY period_index
            """,(rs,i)->new za.co.mawa.bes.service.RecurringAutoDraftRules.LedgerPeriod(rs.getInt(1),rs.getString(2),
                rs.getObject(3,LocalDate.class),rs.getObject(4,LocalDate.class),
                rs.getObject(5,LocalDate.class),rs.getObject(6,LocalDate.class)),a.revision());
        return za.co.mawa.bes.service.RecurringAutoDraftRules.next(a.terms(),ledger,today);
    }
    @GetMapping("/agreement/operations")
    public Map<String,Object> operationalMonitor(@PathVariable String clientId,Authentication actor,
                @RequestHeader(value="X-Role",required=false) String role) {
        return operationalMonitor(clientId,actor,role,true);
    }

    /** Lightweight portfolio row; same authorization and pricing rules as the detailed view. */
    @GetMapping("/agreement/operations/summary")
    public Map<String,Object> operationalSummary(@PathVariable String clientId,Authentication actor,
                @RequestHeader(value="X-Role",required=false) String role) {
        return operationalMonitor(clientId,actor,role,false);
    }

    private Map<String,Object> operationalMonitor(String clientId,Authentication actor,String role,boolean detail) {
        String assignment=authorize(clientId,actor,role);
        LocalDate today=LocalDate.now(ZoneId.of("Africa/Johannesburg"));
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("businessDate",today);
        result.put("currency","ZAR");
        result.put("forecastDays",90);
        result.put("forecastStatus","NOT_APPROVED");
        var a=operationalAgreement(clientId,assignment);
        if (a==null) { result.put("status","NOT_APPROVED"); return result; }
        result.put("revisionId",a.revision());
        result.put("lifecycleState",a.lifecycle());
        result.put("billingTiming",a.terms().billingTiming());
        result.put("autoDraftEnabled",a.automatic());
        if (detail) result.put("periods",jdbc.queryForList("""
            SELECT l.period_index AS periodIndex,l.period_start AS periodStart,l.period_end AS periodEnd,
              l.status,l.net_cents AS netCents,l.tax_cents AS taxCents,l.total_cents AS totalCents,l.invoice_id AS invoiceId,
              i.status AS invoiceStatus,i.balance_cents AS balanceCents,i.due_date AS dueDate
            FROM reseller_recurring_billing_period l LEFT JOIN invoice i ON i.id=l.invoice_id
            WHERE l.revision_id=? ORDER BY l.period_index DESC LIMIT 100
            """,a.revision()));
        result.put("outstanding",jdbc.queryForMap("""
            SELECT COUNT(*) AS invoiceCount,COALESCE(SUM(i.balance_cents),0) AS balanceCents,
              COALESCE(SUM(CASE WHEN i.due_date<? THEN i.balance_cents ELSE 0 END),0) AS overdueCents
            FROM reseller_recurring_billing_period l JOIN invoice i ON i.id=l.invoice_id
            WHERE l.revision_id=? AND l.status='LOCAL_ISSUED' AND i.source_type='RESELLER_RECURRING'
              AND i.balance_cents>0
            """,today,a.revision()));
        if (detail) result.put("recentRuns",jdbc.queryForList("""
            SELECT run_mode AS mode,period_index AS periodIndex,status,actor,evidence_reference AS evidenceReference,
              started_at AS startedAt,finished_at AS finishedAt
            FROM reseller_recurring_billing_run WHERE client_tenant_id=? AND revision_id=?
            ORDER BY started_at DESC,id DESC LIMIT 100
            """,clientId,a.revision()));
        var recent=jdbc.queryForList("""
            SELECT status FROM reseller_recurring_billing_run WHERE client_tenant_id=? AND revision_id=?
            ORDER BY started_at DESC,id DESC LIMIT 1
            """,String.class,clientId,a.revision());
        Long unresolved=jdbc.queryForObject("""
            SELECT COUNT(*) FROM reseller_recurring_billing_run WHERE client_tenant_id=? AND revision_id=? AND status='STARTED'
            """,Long.class,clientId,a.revision());
        result.put("unresolvedStartedCount",unresolved);
        if (detail) result.put("unresolvedStartedRuns",jdbc.queryForList("""
            SELECT run_mode AS mode,period_index AS periodIndex,actor,evidence_reference AS evidenceReference,started_at AS startedAt
            FROM reseller_recurring_billing_run WHERE client_tenant_id=? AND revision_id=? AND status='STARTED'
            ORDER BY started_at,id LIMIT 100
            """,clientId,a.revision()));
        result.put("runRequiresReview",(unresolved!=null && unresolved>0)
            || (!recent.isEmpty() && java.util.Set.of("STARTED","FAILED_REVIEW").contains(recent.get(0))));
        result.put("retryAllowed",false);
        if (!"ACTIVE".equals(a.lifecycle())) { result.put("status","INACTIVE"); result.put("forecastStatus","INACTIVE"); return result; }
        try {
            var decision=operationalDecision(a,today);
            result.put("status",decision.status());
            result.put("periodIndex",decision.index());
            result.put("nextBillingDate",a.terms().period(decision.index()).invoiceDate());
            result.put("retryAllowed","DUE".equals(decision.status()) && draftEnabled && (!a.terms().advance() || retailAdvanceEnabled)
                && access.hasPermission("reseller-recurring-billing-approve",role)
                && access.hasPermission("reseller-recurring-billing-create-draft",role));
            var selection=za.co.mawa.bes.service.RecurringRetailForecastRules.select(a.terms(),decision.index(),decision.status(),today);
            result.put("forecastStatus",selection.status());
            result.put("forecastScheduledCount",selection.indices().size());
            var quotes=new java.util.ArrayList<Map<String,Object>>();
            int unavailableCount=0;
            // Each future period is independently authorized, including both service boundaries.
            // This is a scenario only: no invoice, entitlement, cursor, journal or provider mutation.
            for (int index:selection.indices()) {
                try {
                    var quote=forecastQuote(clientId,assignment,a,index,actor,role);
                    quotes.add(quote);
                    if (index==decision.index()) result.put("indicativeNext",quote);
                } catch (RuntimeException unavailable) { unavailableCount++; }
            }
            result.put("forecastKnownCount",quotes.size());
            result.put("forecastUnavailableCount",unavailableCount);
            result.put("forecastPeriods",quotes);
            result.put("forecastUnavailable",unavailableCount>0);
            if (unavailableCount>0 && "SCHEDULED".equals(selection.status())) result.put("forecastStatus","PARTIAL");
            if (detail && selection.indices().isEmpty() && !"AWAITING_ISSUE".equals(decision.status())) {
                try {
                    result.put("indicativeNext",forecastQuote(clientId,assignment,a,decision.index(),actor,role));
                } catch (RuntimeException unavailable) { result.put("forecastUnavailable",true); }
            }
        } catch (RuntimeException invalid) {
            result.put("status","LEDGER_REVIEW");
            result.put("forecastStatus","LEDGER_REVIEW");
            result.put("retryAllowed",false);
        }
        return result;
    }

    private Map<String,Object> forecastQuote(String clientId,String assignment,OperationalAgreement a,int index,
            Authentication actor,String role) {
        var period=a.terms().period(index);
        if (!assignment.equals(authorize(clientId,actor,role,period.start()))
                || !assignment.equals(authorize(clientId,actor,role,period.end()))) throw forbidden();
        return calculateAuthorizedPreview(clientId,assignment,a.revision(),new VatPreviewRequest(index,a.treatment()),null);
    }

    public record ReviewedDraftRun(long revisionId,int periodIndex,String evidenceReference) {}
    @PostMapping("/agreement/operations/recover-draft")
    public Map<String,Object> recoverDraft(@PathVariable String clientId,Authentication actor,
                @RequestHeader(value="X-Role",required=false) String role,@RequestBody ReviewedDraftRun request) {
        String assignment=authorize(clientId,actor,role);
        if (!draftEnabled || !access.hasPermission("reseller-recurring-billing-approve",role)
                || !access.hasPermission("reseller-recurring-billing-create-draft",role)) throw forbidden();
        if (request==null || request.revisionId()<=0 || request.periodIndex()<0 || request.periodIndex()>1200
                || request.evidenceReference()==null || request.evidenceReference().isBlank()
                || request.evidenceReference().length()>255)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Expected period and recovery evidence required");
        var selected=operationalAgreement(clientId,assignment);
        if (selected==null || selected.revision()!=request.revisionId())
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Agreement changed; refresh");
        String status=runJournal.run(clientId,request.revisionId(),request.periodIndex(),"REVIEWED",actor.getName(),
                request.evidenceReference().trim(),()->new org.springframework.transaction.support.TransactionTemplate(billingTransactionManager)
                .execute(tx->{
                    assertSharedTenantTransaction();
                    lockClient(clientId);
                    var a=operationalAgreement(clientId,assignment);
                    if (a==null || a.revision()!=request.revisionId() || !"ACTIVE".equals(a.lifecycle()))
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"Agreement changed; refresh");
                    var decision=operationalDecision(a,LocalDate.now(ZoneId.of("Africa/Johannesburg")));
                    if (!za.co.mawa.bes.service.ReviewedRetailRecoveryRules.matches(a.revision(),a.lifecycle(),
                            decision.index(),decision.status(),request.revisionId(),request.periodIndex()))
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"Selected period no longer due; refresh history");
                    if (!assignment.equals(authorize(clientId,actor,role,a.terms().period(decision.index()).start()))) throw forbidden();
                    var prepared=prepareAuthorizedPeriod(clientId,assignment,actor.getName(),false,actor,role);
                    if (!"PREPARED_NOT_POSTED".equals(prepared.get("status"))
                            || ((Number)prepared.get("periodIndex")).intValue()!=decision.index())
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"Prepared period changed");
                    var created=createAuthorizedDraft(clientId,assignment,decision.index(),false,actor,role);
                    return (String)created.get("status");
                }));
        return Map.of("status",status,"revisionId",request.revisionId(),"periodIndex",request.periodIndex());
    }

    /** Persist a due-period calculation snapshot, without allocating an invoice number or posting. */
    @PostMapping("/agreement/prepare-next-period")
    @Transactional
    public Map<String,Object> prepareNextPeriod(@PathVariable String clientId, Authentication actor,
            @RequestHeader(value="X-Role", required=false) String role) {
        String assignment = authorize(clientId, actor, role);
        if (!access.hasPermission("reseller-recurring-billing-approve", role)) throw forbidden();
        return prepareAuthorizedPeriod(clientId, assignment, actor.getName(), false, actor, role);
    }

    private Map<String,Object> prepareAuthorizedPeriod(String clientId, String assignment, String actorName, boolean background, Authentication actor, String role) {
        assertSharedTenantTransaction();
        lockClient(clientId);
        List<Map<String,Object>> agreements = jdbc.queryForList("""
            SELECT revision_id AS revisionId, tax_treatment AS taxTreatment
            FROM reseller_recurring_billing_agreement WHERE client_tenant_id = ? AND assignment_id = ?
                AND status = 'APPROVED_POSTING_DISABLED' AND lifecycle_state='ACTIVE' FOR UPDATE
            """, clientId, assignment);
        if (agreements.size() != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "Approved agreement required");
        long revision = ((Number) agreements.get(0).get("revisionId")).longValue();
        // Do not advance to another period while a prior period has not been posted.
        List<Map<String,Object>> existing = jdbc.queryForList("""
            SELECT period_index AS periodIndex, period_start AS periodStart, period_end AS periodEnd,
                   invoice_date AS invoiceDate, due_date AS dueDate, net_cents AS netCents,
                   tax_cents AS taxCents, total_cents AS totalCents, status, invoice_id AS invoiceId
            FROM reseller_recurring_billing_period WHERE revision_id = ? AND status IN ('PREPARED_NOT_POSTED','DRAFT_CREATED')
            ORDER BY period_index LIMIT 1
            """, revision);
        if (!existing.isEmpty()) return existing.get(0);
        Integer unfinished = jdbc.queryForObject("SELECT COUNT(*) FROM reseller_recurring_billing_period WHERE revision_id = ? AND status <> 'LOCAL_ISSUED'", Integer.class, revision);
        if (unfinished == null || unfinished != 0) throw new IllegalStateException("Unrecognised billing period status; reconciliation required");
        Integer index = jdbc.queryForObject("SELECT COALESCE(MAX(period_index) + 1, 0) FROM reseller_recurring_billing_period WHERE revision_id = ?", Integer.class, revision);
        var request = new VatPreviewRequest(index, (String) agreements.get(0).get("taxTreatment"));
        Map<String,Object> preview = background ? calculateAuthorizedPreview(clientId, assignment, revision, request, null)
                : vatPreview(clientId, revision, actor, role, request);
        requireRetailAdvance(clientId, assignment, actor, role, background, preview);
        if (background) verifyBackgroundAssignment(clientId, assignment, (LocalDate) preview.get("periodStart"));
        LocalDate invoiceDate = (LocalDate) preview.get("illustrativeInvoiceDate");
        if (invoiceDate.isAfter(LocalDate.now(ZoneId.of("Africa/Johannesburg"))))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Billing period is not due");
        jdbc.update("""
            INSERT INTO reseller_recurring_billing_period
              (revision_id, period_index, period_start, period_end, invoice_date, due_date,
               net_cents, tax_cents, total_cents, vat_policy_id, vat_rate_percent, tax_treatment, prepared_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, revision, index, preview.get("periodStart"), preview.get("periodEnd"), invoiceDate,
                preview.get("illustrativeDueDate"), preview.get("netCents"), preview.get("taxCents"),
                preview.get("totalCents"), preview.get("vatPolicyId"), preview.get("vatRatePercent"),
                preview.get("taxTreatment"), actorName);
        preview.put("status", "PREPARED_NOT_POSTED");
        return preview;
    }

    /** Create only a local draft; no issuance, external posting or period advancement. */
    @PostMapping("/agreement/periods/{periodIndex}/create-draft")
    @Transactional
    public Map<String,Object> createDraft(@PathVariable String clientId, @PathVariable int periodIndex,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role) {
        String assignment = authorize(clientId, actor, role);
        if (!draftEnabled || !access.hasPermission("reseller-recurring-billing-create-draft", role)) throw forbidden();
        return createAuthorizedDraft(clientId, assignment, periodIndex, false, actor, role);
    }

    private Map<String,Object> createAuthorizedDraft(String clientId, String assignment, int periodIndex, boolean background, Authentication actor, String role) {
        assertSharedTenantTransaction();
        lockClient(clientId);
        List<Map<String,Object>> rows = jdbc.queryForList("""
            SELECT l.*, p.partner_id, p.description, r.product_id
            FROM reseller_recurring_billing_period l
            JOIN reseller_recurring_billing_agreement a ON a.revision_id = l.revision_id
            JOIN reseller_recurring_billing_proposal p ON p.revision_id = a.revision_id
            JOIN reseller_recurring_billing_mapping_review r ON r.revision_id = a.revision_id
            WHERE a.client_tenant_id = ? AND a.assignment_id = ? AND l.period_index = ?
              AND a.status = 'APPROVED_POSTING_DISABLED' AND a.lifecycle_state='ACTIVE'
            FOR UPDATE
            """, clientId, assignment, periodIndex);
        if (rows.size() != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "Prepared period required");
        Map<String,Object> row = rows.get(0);
        if ("DRAFT_CREATED".equals(row.get("status")) && row.get("invoice_id") != null) {
            String invoiceId = row.get("invoice_id").toString();
            var existing = invoices.getInvoice(invoiceId).orElseThrow(() -> new IllegalStateException("Linked draft is missing"));
            if (!za.co.mawa.bes.service.InvoiceService.RECURRING_SOURCE.equals(existing.getSourceType())
                    || !"DRAFT".equals(existing.getStatus()))
                throw new IllegalStateException("Linked recurring invoice requires reconciliation");
            return Map.of("status", "DRAFT_CREATED", "invoiceId", invoiceId);
        }
        if (!"PREPARED_NOT_POSTED".equals(row.get("status")) || row.get("invoice_id") != null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Period cannot generate a draft");
        long revision = ((Number) row.get("revision_id")).longValue();
        var request = new VatPreviewRequest(periodIndex, (String) row.get("tax_treatment"));
        Map<String,Object> preview = background ? calculateAuthorizedPreview(clientId, assignment, revision, request, null)
                : vatPreview(clientId, revision, actor, role, request);
        requireRetailAdvance(clientId, assignment, actor, role, background, preview);
        if (background) verifyBackgroundAssignment(clientId, assignment, (LocalDate) preview.get("periodStart"));
        long net = ((Number) row.get("net_cents")).longValue();
        long tax = ((Number) row.get("tax_cents")).longValue();
        long total = ((Number) row.get("total_cents")).longValue();
        LocalDate date = LocalDate.parse(row.get("invoice_date").toString());
        LocalDate due = LocalDate.parse(row.get("due_date").toString());
        if (net != ((Number) preview.get("netCents")).longValue()
                || tax != ((Number) preview.get("taxCents")).longValue()
                || total != ((Number) preview.get("totalCents")).longValue()
                || !row.get("vat_policy_id").equals(preview.get("vatPolicyId"))
                || new BigDecimal(row.get("vat_rate_percent").toString()).compareTo((BigDecimal) preview.get("vatRatePercent")) != 0
                || !date.equals(preview.get("illustrativeInvoiceDate")) || !due.equals(preview.get("illustrativeDueDate"))
                || date.isAfter(LocalDate.now(ZoneId.of("Africa/Johannesburg"))))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Prepared calculation changed; manual review required");
        var invoice = new za.co.mawa.bes.entity.InvoiceEntity();
        invoice.setSourceType(za.co.mawa.bes.service.InvoiceService.RECURRING_SOURCE);
        invoice.setSourceId(java.util.UUID.nameUUIDFromBytes((revision + ":" + periodIndex)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
        invoice.setPartnerId((String) row.get("partner_id"));
        invoice.setInvoiceDate(date); invoice.setDueDate(due); invoice.setStatus("DRAFT");
        invoice.setSubtotalCents(net); invoice.setTaxCents(tax); invoice.setTotalCents(total);
        // Freeze the explanation with the draft, without altering the single financial line.
        invoice.setNotes((String) preview.get("prorationNote"));
        String userId = UserContext.getCurrentUserId();
        if (userId == null || userId.isBlank() || userId.length() > 36) throw forbidden();
        invoice.setCreatedBy(userId); invoice.setCurrency("ZAR");
        invoice.setVatPricingMethodSnapshot("EXCLUSIVE");
        invoice.setVatRegisteredSnapshot((Boolean) preview.get("vatRegistered"));
        invoice.setVatPolicyCapturedAt(java.time.LocalDateTime.now());
        var line = new za.co.mawa.bes.entity.InvoiceLineEntity();
        line.setProductId((String) row.get("product_id")); line.setDescription((String) row.get("description"));
        line.setQuantity(1.0); line.setUnitPriceCents(net); line.setSubtotalCents(net);
        line.setTaxCents(tax); line.setTotalCents(total);
        line.setVatTreatmentSnapshot((String) row.get("tax_treatment"));
        line.setVatRatePercentSnapshot((BigDecimal) preview.get("vatRatePercent"));
        invoice.getLines().add(line);
        var saved = invoices.createRecurringDraft(invoice);
        assertSharedTenantTransaction();
        if (jdbc.update("""
            UPDATE reseller_recurring_billing_period SET invoice_id = ?, status = 'DRAFT_CREATED'
            WHERE revision_id = ? AND period_index = ? AND status = 'PREPARED_NOT_POSTED' AND invoice_id IS NULL
            """, saved.getId(), revision, periodIndex) != 1)
            throw new IllegalStateException("Billing period link failed");
        return Map.of("status", "DRAFT_CREATED", "invoiceId", saved.getId());
    }

    public record LocalIssueRequest(String evidenceReference, String invoiceId, LocalDate confirmedIssueDate) {
        public LocalIssueRequest(String evidenceReference, String invoiceId) { this(evidenceReference, invoiceId, null); }
    }

    /** Test-only local issuance. Never queues Xero, sends mail or enables payments. */
    @PostMapping("/agreement/periods/{periodIndex}/issue-local")
    @Transactional
    public Map<String,Object> issueLocal(@PathVariable String clientId, @PathVariable int periodIndex,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role,
            @RequestBody LocalIssueRequest request) {
        String assignment = authorize(clientId, actor, role);
        if (!draftEnabled || !localIssueEnabled || !access.hasPermission("reseller-recurring-billing-issue-local", role)) throw forbidden();
        if (periodIndex < 0 || periodIndex > 1200 || request == null || request.invoiceId() == null || request.evidenceReference() == null
                || request.evidenceReference().isBlank() || request.evidenceReference().trim().length() > 255)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invoice ID and issuance evidence required");
        String issuer = UserContext.getCurrentUserId();
        if (issuer == null || issuer.isBlank() || issuer.length() > 36) throw forbidden();
        assertSharedTenantTransaction();
        lockClient(clientId);
        List<Map<String,Object>> rows = jdbc.queryForList("""
            SELECT l.*, p.partner_id, p.description, r.product_id
            FROM reseller_recurring_billing_period l
            JOIN reseller_recurring_billing_agreement a ON a.revision_id = l.revision_id
            JOIN reseller_recurring_billing_proposal p ON p.revision_id = a.revision_id
            JOIN reseller_recurring_billing_mapping_review r ON r.revision_id = a.revision_id
            WHERE a.client_tenant_id = ? AND a.assignment_id = ? AND l.period_index = ?
              AND a.status = 'APPROVED_POSTING_DISABLED' FOR UPDATE
            """, clientId, assignment, periodIndex);
        if (rows.size() != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "Linked draft required");
        Map<String,Object> row = rows.get(0);
        String invoiceId = request.invoiceId();
        if (!invoiceId.equals(row.get("invoice_id")))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Invoice selection changed; reload agreement");
        var invoice = entityManager.find(za.co.mawa.bes.entity.InvoiceEntity.class, invoiceId,
                jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (invoice == null || !za.co.mawa.bes.service.InvoiceService.RECURRING_SOURCE.equals(invoice.getSourceType()))
            throw new IllegalStateException("Linked recurring invoice missing or inconsistent");
        if ("LOCAL_ISSUED".equals(row.get("status"))) {
            if (!"ISSUED".equals(invoice.getStatus()) || row.get("local_issued_at") == null
                    || row.get("actual_invoice_date") == null || row.get("actual_due_date") == null
                    || !invoice.getInvoiceDate().toString().equals(row.get("actual_invoice_date").toString())
                    || !invoice.getDueDate().toString().equals(row.get("actual_due_date").toString()))
                throw new IllegalStateException("Local issuance requires reconciliation");
            return Map.of("status", "LOCAL_ISSUED", "invoiceId", invoiceId, "actualInvoiceDate", row.get("actual_invoice_date").toString(), "actualDueDate", row.get("actual_due_date").toString());
        }
        if (!"DRAFT_CREATED".equals(row.get("status")) || !"DRAFT".equals(invoice.getStatus()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Period has no unissued draft");
        if (invoice.getCreatedBy() == null || issuer.equalsIgnoreCase(invoice.getCreatedBy())) throw forbidden();
        long revision = ((Number) row.get("revision_id")).longValue();
        Integer earlier = jdbc.queryForObject("SELECT COUNT(*) FROM reseller_recurring_billing_period WHERE revision_id = ? AND period_index < ? AND status = 'LOCAL_ISSUED'", Integer.class, revision, periodIndex);
        if (earlier == null || earlier != periodIndex)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Earlier periods require reconciliation");
        LocalDate date = LocalDate.parse(row.get("invoice_date").toString());
        LocalDate due = LocalDate.parse(row.get("due_date").toString());
        LocalDate today = LocalDate.now(ZoneId.of("Africa/Johannesburg"));
        za.co.mawa.bes.service.RecurringIssueDates dates;
        try {
            dates = za.co.mawa.bes.service.RecurringIssueDates.resolve(date, due, today,
                    request.confirmedIssueDate(), catchupAllowed());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage());
        }
        Map<String,Object> preview = vatPreview(clientId, revision, actor, role,
                new VatPreviewRequest(periodIndex, (String) row.get("tax_treatment")));
        requireRetailAdvance(clientId, assignment, actor, role, false, preview);
        long net = ((Number) row.get("net_cents")).longValue();
        long tax = ((Number) row.get("tax_cents")).longValue();
        long total = ((Number) row.get("total_cents")).longValue();
        String sourceId = java.util.UUID.nameUUIDFromBytes((revision + ":" + periodIndex)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        if (!sourceId.equals(invoice.getSourceId()) || !java.util.Objects.equals(row.get("partner_id"), invoice.getPartnerId())
                || !date.equals(invoice.getInvoiceDate()) || !due.equals(invoice.getDueDate())
                || !date.equals(preview.get("illustrativeInvoiceDate")) || !due.equals(preview.get("illustrativeDueDate"))
                || net != ((Number) preview.get("netCents")).longValue() || tax != ((Number) preview.get("taxCents")).longValue()
                || total != ((Number) preview.get("totalCents")).longValue()
                || !row.get("vat_policy_id").equals(preview.get("vatPolicyId"))
                || new BigDecimal(row.get("vat_rate_percent").toString()).compareTo((BigDecimal) preview.get("vatRatePercent")) != 0
                || !java.util.Objects.equals(invoice.getSubtotalCents(), net) || !java.util.Objects.equals(invoice.getTaxCents(), tax)
                || !java.util.Objects.equals(invoice.getTotalCents(), total) || !java.util.Objects.equals(invoice.getBalanceCents(), total)
                || !java.util.Objects.equals(invoice.getPaidCents(), 0L) || !java.util.Objects.equals(invoice.getCreditedCents(), 0L)
                || !java.util.Objects.equals(invoice.getDiscountCents(), 0L)
                || !"ZAR".equals(invoice.getCurrency()) || !"EXCLUSIVE".equals(invoice.getVatPricingMethodSnapshot())
                || !java.util.Objects.equals(invoice.getVatRegisteredSnapshot(), preview.get("vatRegistered"))
                || invoice.getXeroInvoiceId() != null || invoice.getIntegrationStatus() != null
                || invoice.getInvoiceNo() == null || invoice.getInvoiceNo().isBlank()
                || !invoice.getPayments().isEmpty() || invoice.getLines().size() != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Draft or approved calculation changed; reconciliation required");
        String expectedProrationNote = (String) preview.get("prorationNote");
        if (!RecurringProrationRules.matchesOrLegacy(invoice.getNotes(), expectedProrationNote))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Draft proration explanation changed; reconciliation required");
        var line = invoice.getLines().get(0);
        if (!java.util.Objects.equals(row.get("product_id"), line.getProductId())
                || !java.util.Objects.equals(row.get("description"), line.getDescription())
                || !java.util.Objects.equals(line.getQuantity(), 1.0)
                || !Boolean.TRUE.equals(line.getShowAmount()) || !java.util.Objects.equals(line.getDiscountCents(), 0L)
                || !java.util.Objects.equals(line.getUnitPriceCents(), net)
                || !java.util.Objects.equals(line.getSubtotalCents(), net)
                || !java.util.Objects.equals(line.getTaxCents(), tax) || !java.util.Objects.equals(line.getTotalCents(), total)
                || !java.util.Objects.equals(row.get("tax_treatment"), line.getVatTreatmentSnapshot())
                || line.getVatRatePercentSnapshot() == null
                || line.getVatRatePercentSnapshot().compareTo((BigDecimal) preview.get("vatRatePercent")) != 0)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Draft invoice line changed; reconciliation required");
        if (!date.equals(dates.invoiceDate())) {
            Map<String,Object> current = calculatePreview(clientId, revision, actor, role,
                    new VatPreviewRequest(periodIndex, (String) row.get("tax_treatment")), dates.invoiceDate());
            // Fail closed on any tax-policy change; never silently change approved financial amounts.
            if (!java.util.Objects.equals(preview.get("vatPolicyId"), current.get("vatPolicyId"))
                    || !java.util.Objects.equals(preview.get("vatRegistered"), current.get("vatRegistered"))
                    || !java.util.Objects.equals(preview.get("vatRatePercent"), current.get("vatRatePercent"))
                    || !java.util.Objects.equals(preview.get("prorationNote"), current.get("prorationNote"))
                    || !java.util.Objects.equals(preview.get("netCents"), current.get("netCents"))
                    || !java.util.Objects.equals(preview.get("taxCents"), current.get("taxCents"))
                    || !java.util.Objects.equals(preview.get("totalCents"), current.get("totalCents"))
                    || !dates.dueDate().equals(current.get("illustrativeDueDate")))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Current tax policy or calculation changed; manual reconciliation required");
        }
        // Legacy unissued drafts can receive the authoritative note at issue time.
        // Already-issued invoices return earlier and are never changed here.
        if (expectedProrationNote != null) invoice.setNotes(expectedProrationNote);
        invoice.setInvoiceDate(dates.invoiceDate());
        invoice.setDueDate(dates.dueDate());
        invoice.setStatus("ISSUED");
        invoice.setUpdatedBy(issuer);
        invoice.setUpdatedAt(java.time.LocalDateTime.now());
        entityManager.flush();
        assertSharedTenantTransaction();
        if (jdbc.update("""
            UPDATE reseller_recurring_billing_period SET status = 'LOCAL_ISSUED', local_issued_by = ?,
                local_issued_at = CURRENT_TIMESTAMP, local_issue_evidence = ?, actual_invoice_date = ?, actual_due_date = ?
            WHERE revision_id = ? AND period_index = ? AND invoice_id = ? AND status = 'DRAFT_CREATED'
            """, issuer, request.evidenceReference().trim(), dates.invoiceDate(), dates.dueDate(), revision, periodIndex, invoiceId) != 1)
            throw new IllegalStateException("Local issuance ledger update failed");
        return Map.of("status", "LOCAL_ISSUED", "invoiceId", invoiceId, "actualInvoiceDate", dates.invoiceDate(), "actualDueDate", dates.dueDate());
    }

    public record XeroPostingRequest(String invoiceId, String approvalHash, String evidenceReference) { }

    @PostMapping("/agreement/periods/{periodIndex}/xero-preview")
    public Map<String,Object> previewXero(@PathVariable String clientId, @PathVariable int periodIndex,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role, @RequestBody XeroPostingRequest request) {
        var selection = xeroSelection(clientId, periodIndex, actor, role, request);
        try { return recurringXero.preview(selection, xeroCoverage(selection, actor, role)); }
        catch (java.io.IOException ex) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Unable to read Xero test ledger; no submission authorised"); }
    }

    @PostMapping("/agreement/periods/{periodIndex}/xero-submit")
    public Map<String,Object> submitXero(@PathVariable String clientId, @PathVariable int periodIndex,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role, @RequestBody XeroPostingRequest request) {
        var selection = xeroSelection(clientId, periodIndex, actor, role, request);
        try { return recurringXero.submit(selection, request.approvalHash(), request.evidenceReference(), xeroCoverage(selection, actor, role)); }
        catch (java.io.IOException ex) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Xero submission could not be verified; check status before any further action"); }
    }

    @PostMapping("/agreement/periods/{periodIndex}/xero-status")
    public Map<String,Object> statusXero(@PathVariable String clientId, @PathVariable int periodIndex,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role, @RequestBody XeroPostingRequest request) {
        return recurringXero.status(xeroSelection(clientId, periodIndex, actor, role, request));
    }

    @PostMapping("/agreement/periods/{periodIndex}/xero-reconcile")
    public Map<String,Object> reconcileXero(@PathVariable String clientId, @PathVariable int periodIndex,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role, @RequestBody XeroPostingRequest request) {
        var selection = xeroSelection(clientId, periodIndex, actor, role, request);
        try { return recurringXero.reconcile(selection, xeroCoverage(selection, actor, role)); }
        catch (java.io.IOException ex) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Unable to verify Xero invoice; reservation retained"); }
    }

    public record EmailTestRequest(String invoiceId, String emailApprovalHash) { }

    @PostMapping("/agreement/periods/{periodIndex}/xero-email-preview")
    public Map<String,Object> previewEmailTest(@PathVariable String clientId, @PathVariable int periodIndex,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role, @RequestBody EmailTestRequest request) {
        var selection=emailSelection(clientId,periodIndex,actor,role,request);
        return recurringEmail.preview(selection,emailCoverage(selection,actor,role));
    }
    @PostMapping("/agreement/periods/{periodIndex}/xero-email-submit")
    public Map<String,Object> submitEmailTest(@PathVariable String clientId, @PathVariable int periodIndex,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role, @RequestBody EmailTestRequest request) {
        var selection=emailSelection(clientId,periodIndex,actor,role,request);
        return recurringEmail.submit(selection,request.emailApprovalHash(),emailCoverage(selection,actor,role));
    }
    @PostMapping("/agreement/periods/{periodIndex}/xero-email-status")
    public Map<String,Object> statusEmailTest(@PathVariable String clientId, @PathVariable int periodIndex,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role, @RequestBody EmailTestRequest request) {
        var selection=emailSelection(clientId,periodIndex,actor,role,request);
        return recurringEmail.status(selection,emailCoverage(selection,actor,role));
    }
    public record ReadinessRequest(String invoiceId,String recipientHash,String evidenceReference,String depositId) { }

    private RecurringXeroPostingJournal.Selection readinessSelection(String clientId,int periodIndex,Authentication actor,String role,
                                                                     ReadinessRequest request,String permission) {
        if(request==null || readiness==null || !readiness.available() || !access.hasPermission(permission,role)) throw forbidden();
        var selection=xeroSelection(clientId,periodIndex,actor,role,new XeroPostingRequest(request.invoiceId(),null,null));
        if(!"POSTED".equals(recurringXero.status(selection).get("status")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Confirmed Xero posting required");
        var posted=postingJournal.postedSnapshot(selection);
        xeroCoverage(selection,actor,role).accept(posted.snapshot().start());
        return selection;
    }
    @PostMapping("/agreement/periods/{periodIndex}/xero-recipient-preview")
    public Map<String,Object> recipientPreview(@PathVariable String clientId,@PathVariable int periodIndex,Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role,@RequestBody ReadinessRequest request) {
        return readiness.recipient(readinessSelection(clientId,periodIndex,actor,role,request,"reseller-recurring-billing-recipient-review"),null,null,false);
    }
    @PostMapping("/agreement/periods/{periodIndex}/xero-recipient-verify")
    public Map<String,Object> recipientVerify(@PathVariable String clientId,@PathVariable int periodIndex,Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role,@RequestBody ReadinessRequest request) {
        return readiness.recipient(readinessSelection(clientId,periodIndex,actor,role,request,"reseller-recurring-billing-recipient-review"),
                request.recipientHash(),request.evidenceReference(),true);
    }
    @PostMapping("/agreement/periods/{periodIndex}/xero-payment-preview")
    public Map<String,Object> paymentPreview(@PathVariable String clientId,@PathVariable int periodIndex,Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role,@RequestBody ReadinessRequest request) {
        if(!access.hasPermission("bank-deposit-reconcile",role) || !access.hasWorkcentreAccess("bank-transactions",role)) throw forbidden();
        var selection=readinessSelection(clientId,periodIndex,actor,role,request,"reseller-recurring-billing-payment-preview");
        var posted=postingJournal.postedSnapshot(selection);
        var snapshot=posted.snapshot();
        za.co.mawa.bes.service.v2.BankTransactionService.parseId(request.depositId());
        var deposit=bankTransactions.get(request.depositId());
        if(deposit.depositId()==null || deposit.date()==null) throw new ResponseStatusException(HttpStatus.CONFLICT,"Current bank credit required");
        boolean candidate=za.co.mawa.bes.xero.RecurringBillingReadinessRules.fullCreditCandidate(snapshot.total(),deposit.amountCents(),
                deposit.availableCents(),deposit.date(),snapshot.date(),LocalDate.now(ZoneId.of("Africa/Johannesburg")),deposit.reference(),snapshot.invoiceNo());
        var result=new LinkedHashMap<String,Object>();
        result.put("invoiceId",selection.invoiceId());result.put("testOnly",true);result.put("status","PAYMENT_PREVIEW_ONLY");
        result.put("depositId",deposit.depositId());result.put("depositDate",deposit.date());result.put("bankReference",deposit.reference());
        result.put("invoiceNumber",snapshot.invoiceNo());result.put("invoiceTotalCents",snapshot.total());result.put("availableCents",deposit.availableCents());
        result.put("exactCandidate",candidate);result.put("allocationAllowed",false);
        boolean captureAllowed=candidate && recurringPayments != null && recurringPayments.available(role)
                && za.co.mawa.bes.service.v2.RecurringPaymentCaptureRules.independent(UserContext.getCurrentUserId(),snapshot.creator(),snapshot.issuer());
        result.put("paymentCaptureAllowed",captureAllowed);
        if(captureAllowed) result.put("paymentApprovalHash",za.co.mawa.bes.service.v2.RecurringPaymentCaptureService.approvalHash(posted,deposit));
        return result;
    }

    public record PaymentCaptureRequest(String invoiceId,String depositId,String paymentApprovalHash,String evidenceReference,boolean confirmed) { }

    private RecurringXeroPostingJournal.Selection paymentSelection(String clientId,int periodIndex,Authentication actor,String role,PaymentCaptureRequest request) {
        if(request==null || readiness==null || !readiness.available() || recurringPayments==null || !recurringPayments.available(role)) throw forbidden();
        return xeroSelection(clientId,periodIndex,actor,role,new XeroPostingRequest(request.invoiceId(),null,null));
    }
    private Map<String,Object> confirmedPaymentPosting(RecurringXeroPostingJournal.Selection selection) {
        // This read does not require the invoice to remain unpaid, so lost-response recovery is possible.
        var state=recurringXero.status(selection);
        if(!"POSTED".equals(state.get("status")) || !(state.get("organisationId") instanceof String)
                || !(state.get("xeroInvoiceId") instanceof String))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Confirmed Xero posting required");
        return state;
    }
    private java.util.function.Consumer<LocalDate> paymentCoverage(RecurringXeroPostingJournal.Selection selection,Authentication actor,String role) {
        return start -> {
            if(!recurringPayments.available(role)) throw forbidden();
            xeroCoverage(selection,actor,role).accept(start);
        };
    }
    @PostMapping("/agreement/periods/{periodIndex}/xero-payment-capture")
    public Map<String,Object> paymentCapture(@PathVariable String clientId,@PathVariable int periodIndex,Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role,@RequestBody PaymentCaptureRequest request) {
        var selection=paymentSelection(clientId,periodIndex,actor,role,request);
        var state=confirmedPaymentPosting(selection);
        return recurringPayments.capture(selection,(String)state.get("organisationId"),(String)state.get("xeroInvoiceId"),role,
                request.depositId(),request.paymentApprovalHash(),request.evidenceReference(),request.confirmed(),paymentCoverage(selection,actor,role));
    }
    @PostMapping("/agreement/periods/{periodIndex}/xero-payment-status")
    public Map<String,Object> paymentCaptureStatus(@PathVariable String clientId,@PathVariable int periodIndex,Authentication actor,
            @RequestHeader(value="X-Role",required=false) String role,@RequestBody PaymentCaptureRequest request) {
        var selection=paymentSelection(clientId,periodIndex,actor,role,request);
        var state=confirmedPaymentPosting(selection);
        return recurringPayments.status(selection,(String)state.get("organisationId"),(String)state.get("xeroInvoiceId"),role,paymentCoverage(selection,actor,role));
    }

    public record XeroPaymentReleaseRequest(String invoiceId,String approvalHash,String evidenceReference) { }
    @PostMapping("/agreement/periods/{periodIndex}/xero-payment-release-{action}")
    public Map<String,Object> releasePayment(@PathVariable String clientId,@PathVariable int periodIndex,@PathVariable String action,
            Authentication actor,@RequestHeader(value="X-Role",required=false) String role,@RequestBody XeroPaymentReleaseRequest request) {
        if(request==null || !java.util.Set.of("preview","submit","status","reconcile").contains(action) || !recurringXeroPayments.available(role)) throw forbidden();
        var selection=paymentSelection(clientId,periodIndex,actor,role,new PaymentCaptureRequest(request.invoiceId(),null,null,null,false));
        var state=confirmedPaymentPosting(selection);
        try {return recurringXeroPayments.execute(selection,(String)state.get("organisationId"),(String)state.get("xeroInvoiceId"),role,action,request.approvalHash(),request.evidenceReference(),paymentCoverage(selection,actor,role));}
        catch(java.io.IOException ex){throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Unable to verify Xero payment; check status before any further action");}
    }

    private RecurringXeroPostingJournal.Selection emailSelection(String clientId,int periodIndex,Authentication actor,String role,EmailTestRequest request) {
        if (request==null || !access.hasPermission("reseller-recurring-billing-email-test",role)) throw forbidden();
        return xeroSelection(clientId,periodIndex,actor,role,new XeroPostingRequest(request.invoiceId(),null,null));
    }
    private java.util.function.Consumer<LocalDate> emailCoverage(RecurringXeroPostingJournal.Selection selection, Authentication actor, String role) {
        return start -> {
            if (!access.hasPermission("reseller-recurring-billing-email-test",role)) throw forbidden();
            xeroCoverage(selection,actor,role).accept(start);
        };
    }

    private RecurringXeroPostingJournal.Selection xeroSelection(String clientId, int periodIndex, Authentication actor, String role, XeroPostingRequest request) {
        String assignment = authorize(clientId, actor, role);
        if (!access.hasPermission("reseller-recurring-billing-xero-test", role)) throw forbidden();
        if (request == null || request.invoiceId() == null || request.invoiceId().isBlank() || request.invoiceId().length() > 36
                || periodIndex < 0 || periodIndex > 1200)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invoice ID and valid billing period required");
        return new RecurringXeroPostingJournal.Selection(TenantContext.getCurrentTenant(), clientId, assignment, periodIndex, request.invoiceId());
    }

    private java.util.function.Consumer<LocalDate> xeroCoverage(RecurringXeroPostingJournal.Selection selection, Authentication actor, String role) {
        return start -> {
            if (!selection.tenant().equals(TenantContext.getCurrentTenant())
                    || !access.hasPermission("reseller-recurring-billing-xero-test", role)
                    || !selection.assignment().equals(authorize(selection.client(), actor, role, start))) throw forbidden();
        };
    }

    /** Fail closed if JDBC and Hibernate are not using the same tenant-local database transaction. */
    private void assertSharedTenantTransaction() {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Billing draft requires an active transaction");
        String tenant = TenantContext.getCurrentTenant();
        String jpaConnection = entityManager.unwrap(org.hibernate.Session.class).doReturningWork(connection -> {
            try (var statement = connection.createStatement();
                 var result = statement.executeQuery("SELECT DATABASE(), CONNECTION_ID(), @@autocommit")) {
                if (!result.next() || !tenant.equals(result.getString(1)) || connection.getAutoCommit())
                    throw new IllegalStateException("Hibernate tenant transaction not established");
                return result.getString(2);
            }
        });
        String jdbcConnection = jdbc.queryForObject("SELECT CONNECTION_ID() FROM DUAL WHERE DATABASE() = ? AND @@autocommit = 0", String.class, tenant);
        if (!jpaConnection.equals(jdbcConnection))
            throw new IllegalStateException("Billing JDBC and JPA do not share the same transaction");
    }

    private void requireRetailAdvance(String clientId,String assignment,Authentication actor,String role,
            boolean background,Map<String,Object> preview) {
        if (!"ADVANCE_FIXED".equals(preview.get("billingTiming"))) return;
        if (!retailAdvanceEnabled || background) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Retail fixed advance requires enabled reviewed billing");
        LocalDate start=(LocalDate)preview.get("periodStart"), end=(LocalDate)preview.get("periodEnd");
        if (start==null || end==null || end.isBefore(start)
                || !assignment.equals(authorize(clientId,actor,role,start))
                || !assignment.equals(authorize(clientId,actor,role,end))) throw forbidden();
    }

    private String authorize(String clientId, Authentication actor, String role) {
        return authorize(clientId, actor, role, null);
    }

    /** Posting additionally requires explicit current agreement/assignment dates covering the service start. */
    private String authorize(String clientId, Authentication actor, String role, LocalDate serviceStart) {
        String tenant = TenantContext.getCurrentTenant();
        if (tenant == null || tenant.isBlank() || tenant.equals(clientId) || actor == null || !actor.isAuthenticated()
                || UserContext.isPlatformSession() || UserContext.isBackgroundSession()
                || UserContext.getHandoffId() != null || UserContext.getSupportGrantId() != null
                || UserContext.isExternalTransactionsBlocked()) throw forbidden();
        if (!access.hasPermission("reseller-recurring-billing-configure", role)) throw forbidden();
        LocalDate today = LocalDate.now(ZoneId.of("Africa/Johannesburg"));
        try {
            JsonNode profile = json.readTree(admin.getResellerProfile(tenant));
            if (!tenant.equals(profile.path("tenantId").asText()) || !"ACTIVE".equals(profile.path("status").asText())
                    || !profile.path("mayInvoiceClients").asBoolean(false)
                    || !valid(profile, "agreementStartDate", "agreementEndDate", today)
                    || (serviceStart != null && (profile.path("agreementStartDate").asText("").isBlank()
                        || !valid(profile, "agreementStartDate", "agreementEndDate", serviceStart)))) throw forbidden();
            JsonNode assignments = json.readTree(admin.getResellerAssignments(tenant, actor.getName()));
            if (!assignments.isArray()) throw forbidden();
            String match = null;
            for (JsonNode a : assignments) {
                if (tenant.equals(a.path("resellerTenantId").asText()) && clientId.equals(a.path("clientTenantId").asText())
                        && "ACTIVE".equals(a.path("status").asText()) && "ACTIVE".equals(a.path("clientTenantStatus").asText())
                        && "RESELLER_TO_CLIENT".equals(a.path("billingResponsibility").asText())
                        && a.path("primaryReseller").asBoolean(false) && valid(a, "validFrom", "validTo", today)
                        && (serviceStart == null || (!a.path("validFrom").asText("").isBlank()
                            && valid(a, "validFrom", "validTo", serviceStart)))) {
                    String id = a.path("id").asText();
                    if (id.isBlank() || match != null) throw forbidden();
                    match = id;
                }
            }
            if (match == null) throw forbidden();
            return match;
        } catch (ResponseStatusException ex) { throw ex; }
        catch (Exception ex) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Unable to verify reseller billing eligibility"); }
    }
    private boolean valid(JsonNode node, String start, String end, LocalDate today) {
        String from = node.path(start).asText("");
        String to = node.path(end).asText("");
        return (from.isBlank() || !LocalDate.parse(from).isAfter(today))
                && (to.isBlank() || !LocalDate.parse(to).isBefore(today));
    }
    private ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "Reseller billing configuration is not authorized");
    }
}
