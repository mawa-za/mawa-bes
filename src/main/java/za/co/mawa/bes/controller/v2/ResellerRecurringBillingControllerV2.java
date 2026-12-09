package za.co.mawa.bes.controller.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.service.ResellerRecurringBillingTerms;
import za.co.mawa.bes.service.TenantAdminService;
import za.co.mawa.bes.service.UserAccessService;
import za.co.mawa.bes.xero.XeroVatCalculation;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Tenant-local, append-only retail billing proposals. Never generates invoices. */
@RestController
@RequestMapping("/v2/reseller-portal/clients/{clientId}/recurring-billing")
public class ResellerRecurringBillingControllerV2 {
    private final TenantAdminService admin;
    private final UserAccessService access;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;

    public ResellerRecurringBillingControllerV2(TenantAdminService admin, UserAccessService access,
                                                 ObjectMapper json, JdbcTemplate jdbc) {
        this.admin = admin; this.access = access; this.json = json; this.jdbc = jdbc;
    }
    public record Proposal(String partnerNumber, String description, String cycle, Long priceCents,
                           LocalDate firstPeriodStart, Integer paymentTermsDays) {}

    @GetMapping
    public Map<String,Object> get(@PathVariable String clientId, Authentication actor,
                                  @RequestHeader(value="X-Role", required=false) String role) {
        String assignment = authorize(clientId, actor, role);
        List<Map<String,Object>> rows = jdbc.queryForList("""
                SELECT revision_id AS revisionId, partner_number AS partnerNumber, description, cycle,
                       price_cents AS priceCents, first_period_start AS firstPeriodStart,
                       payment_terms_days AS paymentTermsDays, created_by AS createdBy
                  FROM reseller_recurring_billing_proposal
                 WHERE assignment_id = ? AND client_tenant_id = ? ORDER BY revision_id DESC LIMIT 1
                """, assignment, clientId);
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("status", rows.isEmpty() ? "NOT_CONFIGURED" : "DRAFT_CONFIGURATION");
        if (!rows.isEmpty()) result.put("proposal", rows.get(0));
        return result;
    }

    @PostMapping
    public Map<String,Object> save(@PathVariable String clientId, Authentication actor,
                                   @RequestHeader(value="X-Role", required=false) String role,
                                   @RequestBody Proposal request) {
        String assignment = authorize(clientId, actor, role);
        try {
            if (request == null || request.partnerNumber() == null || request.partnerNumber().isBlank()
                    || request.partnerNumber().length() > 20)
                throw new IllegalArgumentException("A local customer partner number is required");
            String number = request.partnerNumber().trim();
            ResellerRecurringBillingTerms terms = new ResellerRecurringBillingTerms(request.description(),
                    request.cycle(), request.priceCents(), request.firstPeriodStart(), request.paymentTermsDays());
            List<String> partners = jdbc.queryForList("""
                    SELECT DISTINCT partner_id FROM partner_view WHERE partner_no = ? AND partner_role = 'CUSTOMER'
                    """, String.class, number);
            if (partners.size() != 1) throw new IllegalArgumentException("Select an existing customer in the reseller ERP");
            jdbc.update("""
                    INSERT INTO reseller_recurring_billing_proposal
                    (assignment_id, client_tenant_id, partner_id, partner_number, description, cycle,
                     price_cents, first_period_start, payment_terms_days, created_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, assignment, clientId, partners.get(0), number, terms.description(), terms.cycle(),
                    terms.priceCents(), terms.firstPeriodStart(), terms.paymentTermsDays(), actor.getName());
            return Map.of("status", "DRAFT_CONFIGURATION", "periodStart", terms.firstPeriodStart(),
                    "periodEnd", terms.periodEnd(), "illustrativeInvoiceDate", terms.nextBoundary(),
                    "illustrativeDueDate", terms.previewDueDate(), "priceBeforeTaxCents", terms.priceCents(),
                    "currency", "ZAR");
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
    }

    public record MappingReview(String productCode, String evidenceReference) {}

    /** Independent human verification of an immutable proposal, not contract activation. */
    @PostMapping("/proposals/{revisionId}/verify-mapping")
    public Map<String,Object> verifyMapping(@PathVariable String clientId, @PathVariable long revisionId,
            Authentication actor, @RequestHeader(value="X-Role", required=false) String role,
            @RequestBody MappingReview review) {
        String assignment = authorize(clientId, actor, role);
        if (!access.hasPermission("reseller-recurring-billing-verify", role)) throw forbidden();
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
                   p.first_period_start AS firstPeriodStart, p.payment_terms_days AS paymentTermsDays,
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
        String assignment = authorize(clientId, actor, role);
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
                   p.payment_terms_days, r.product_id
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
                    rs.getInt("payment_terms_days")), rs.getString("product_id")), revisionId, assignment, clientId);
        if (proposals.size() != 1) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Latest independently reviewed customer mapping required");
        PreviewProposal proposal = proposals.get(0);
        ResellerRecurringBillingTerms.BillingPeriod period = proposal.terms().period(request.periodIndex());
        LocalDate invoiceDate = period.invoiceDate();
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
            amounts = XeroVatCalculation.calculate(BigDecimal.valueOf(proposal.terms().priceCents(), 2),
                    standardRate, XeroVatCalculation.PricingMethod.EXCLUSIVE, treatment, policy.registered());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage());
        }
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("status", "INDICATIVE_PREVIEW_ONLY");
        result.put("revisionId", revisionId);
        result.put("periodIndex", request.periodIndex());
        result.put("periodStart", period.start());
        result.put("periodEnd", period.end());
        result.put("illustrativeInvoiceDate", invoiceDate);
        result.put("illustrativeDueDate", period.dueDate());
        result.put("currency", "ZAR");
        result.put("netCents", amounts.net().movePointRight(2).longValueExact());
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

    private String authorize(String clientId, Authentication actor, String role) {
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
                    || !valid(profile, "agreementStartDate", "agreementEndDate", today)) throw forbidden();
            JsonNode assignments = json.readTree(admin.getResellerAssignments(tenant, actor.getName()));
            if (!assignments.isArray()) throw forbidden();
            String match = null;
            for (JsonNode a : assignments) {
                if (tenant.equals(a.path("resellerTenantId").asText()) && clientId.equals(a.path("clientTenantId").asText())
                        && "ACTIVE".equals(a.path("status").asText()) && "ACTIVE".equals(a.path("clientTenantStatus").asText())
                        && "RESELLER_TO_CLIENT".equals(a.path("billingResponsibility").asText())
                        && a.path("primaryReseller").asBoolean(false) && valid(a, "validFrom", "validTo", today)) {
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
