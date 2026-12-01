package za.co.mawa.bes.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.entity.access.TenantSupportGrantEntity;
import za.co.mawa.bes.repository.access.TenantSupportGrantRepository;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** MWE-292: consent is checked in the tenant database, not in the admin UI. */
@Service
public class TenantSupportAccessService {
    private static final long OTP_TTL_MS = 10 * 60_000L;
    private static final long OTP_SESSION_MS = 60 * 60_000L;
    private static final List<Integer> WINDOW_MINUTES = List.of(15, 30, 60, 120, 240);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final TenantSupportGrantRepository grants;
    private final UserAccessService access;
    private final String otpKey;

    public TenantSupportAccessService(TenantSupportGrantRepository grants, UserAccessService access,
                                      @Value("${jwt.secret}") String jwtSecret) {
        this.grants = grants;
        this.access = access;
        this.otpKey = jwtSecret;
    }

    public record AuthorisedGrant(String id, long sessionExpiresAt) {}

    private void assertOwner() {
        if (UserContext.isPlatformSession()) throw new SecurityException("Platform sessions cannot authorise support access");
        access.assertPermission("tenant-support-authorize", null);
    }

    private String tenant() {
        String tenant = TenantContext.getCurrentTenant();
        if (!StringUtils.hasText(tenant)) throw new SecurityException("Tenant context is required");
        return tenant;
    }

    private TenantSupportGrantEntity newGrant(String mode, Date expiry) {
        String who = UserContext.getCurrentUser();
        if (!StringUtils.hasText(who)) throw new SecurityException("Authenticated owner is required");
        Date now = new Date();
        TenantSupportGrantEntity grant = new TenantSupportGrantEntity();
        grant.setId(UUID.randomUUID().toString());
        grant.setMode(mode);
        grant.setIssuedBy(who);
        grant.setCreatedAt(now);
        grant.setExpiresAt(expiry);
        grant.setSessionExpiresAt(expiry);
        return grant;
    }

    /** Read metadata only; never return a previous OTP or its hash. */
    @Transactional(readOnly = true)
    public Map<String, Object> status() {
        assertOwner(); tenant();
        Date now = new Date();
        return grants.findByRevokedAtIsNullOrderByCreatedAtDesc().stream()
                .filter(g -> g.getSessionExpiresAt().after(now))
                .findFirst().map(this::publicView).orElseGet(() -> Map.of("status", "CLOSED"));
    }

    /** Explicitly revokes *all* prior grants, also terminating their existing sessions. */
    @Transactional
    public Map<String, Object> openWindow(int minutes) {
        assertOwner(); tenant();
        if (!WINDOW_MINUTES.contains(minutes)) throw new IllegalArgumentException("Choose 15, 30, 60, 120 or 240 minutes");
        revokePrior();
        TenantSupportGrantEntity grant = newGrant("WINDOW", new Date(System.currentTimeMillis() + minutes * 60_000L));
        grants.saveAndFlush(grant);
        access.audit("TENANT_SUPPORT_WINDOW_OPENED", "TENANT_SUPPORT", grant.getId(), "Owner consent", "Window: " + minutes + " minutes");
        return publicView(grant);
    }

    @Transactional
    public Map<String, Object> issueOtp() {
        assertOwner(); tenant();
        revokePrior();
        TenantSupportGrantEntity grant = newGrant("OTP", new Date(System.currentTimeMillis() + OTP_TTL_MS));
        // 8-digit CSPRNG one-time code, stored only as an HMAC bound to the tenant and grant.
        String otp = String.format(java.util.Locale.ROOT, "%08d", RANDOM.nextInt(100_000_000));
        grant.setOtpHash(hmac(tenant(), grant.getId(), otp));
        grants.saveAndFlush(grant);
        access.audit("TENANT_SUPPORT_OTP_ISSUED", "TENANT_SUPPORT", grant.getId(), "Owner consent", "OTP generated; code not logged");
        Map<String, Object> result = new LinkedHashMap<>(publicView(grant));
        result.put("otp", otp);
        return result;
    }

    @Transactional
    public Map<String, Object> close() {
        assertOwner(); tenant();
        revokePrior();
        access.audit("TENANT_SUPPORT_ACCESS_REVOKED", "TENANT_SUPPORT", tenant(), "Owner request", "All active grants revoked");
        return Map.of("status", "CLOSED");
    }

    private void revokePrior() {
        Date now = new Date();
        for (TenantSupportGrantEntity g : grants.findByRevokedAtIsNullOrderByCreatedAtDesc()) {
            g.setRevokedAt(now);
            grants.save(g);
        }
        grants.flush();
    }

    private Map<String, Object> publicView(TenantSupportGrantEntity g) {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("id", g.getId());
        info.put("status", "OTP".equals(g.getMode())
                ? (g.getConsumedAt() == null ? "OTP_ISSUED" : "ACTIVE_SESSION") : "OPEN");
        info.put("mode", g.getMode());
        info.put("expiresAt", g.getConsumedAt() == null ? g.getExpiresAt() : g.getSessionExpiresAt());
        info.put("issuedBy", g.getIssuedBy());
        return info;
    }

    /** Internal-only. Must be called before issuing any signed platform handoff token. */
    @Transactional
    public AuthorisedGrant authoriseHandoff(String otp) {
        tenant();
        Date now = new Date();
        List<TenantSupportGrantEntity> active = grants.findByRevokedAtIsNullOrderByCreatedAtDesc();
        if (StringUtils.hasText(otp)) {
            if (!otp.matches("[0-9]{8}")) throw new SecurityException("Invalid or expired tenant support OTP");
            for (TenantSupportGrantEntity g : active) {
                if (!"OTP".equals(g.getMode()) || g.getConsumedAt() != null || !g.getExpiresAt().after(now)
                        || g.getFailedAttempts() >= 5) continue;
                if (MessageDigest.isEqual(hmac(tenant(), g.getId(), otp).getBytes(StandardCharsets.US_ASCII),
                        g.getOtpHash().getBytes(StandardCharsets.US_ASCII))) {
                    Date sessionEnd = new Date(System.currentTimeMillis() + OTP_SESSION_MS);
                    if (grants.consumeOtp(g.getId(), now, sessionEnd) != 1)
                        throw new SecurityException("Tenant support OTP has already been used");
                    return new AuthorisedGrant(g.getId(), sessionEnd.getTime());
                }
                grants.recordInvalidAttempt(g.getId(), now);
            }
            throw new SecurityException("Invalid or expired tenant support OTP");
        }
        return active.stream()
                .filter(g -> "WINDOW".equals(g.getMode()) && g.getExpiresAt().after(now))
                .findFirst()
                .map(g -> new AuthorisedGrant(g.getId(), g.getSessionExpiresAt().getTime()))
                .orElseThrow(() -> new SecurityException("Tenant owner must issue an OTP or open a support window"));
    }

    /** Called at exchange, on *every* platform request, and before refresh. */
    @Transactional(readOnly = true)
    public void assertActiveSession(String grantId, long expiresAtMillis) {
        tenant();
        if (!StringUtils.hasText(grantId)) throw new SecurityException("Tenant support consent is missing");
        TenantSupportGrantEntity grant = grants.findById(grantId)
                .orElseThrow(() -> new SecurityException("Tenant support consent no longer exists"));
        long now = System.currentTimeMillis();
        if (grant.getRevokedAt() != null || grant.getSessionExpiresAt().getTime() <= now
                || expiresAtMillis <= now || expiresAtMillis > grant.getSessionExpiresAt().getTime())
            throw new SecurityException("Tenant support access was revoked or has expired");
        if ("OTP".equals(grant.getMode()) && grant.getConsumedAt() == null)
            throw new SecurityException("Tenant support OTP has not been redeemed");
    }

    private String hmac(String tenantId, String id, String otp) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(otpKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sum = mac.doFinal((tenantId + ":" + id + ":" + otp).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(sum);
        } catch (Exception ex) { throw new IllegalStateException("Unable to secure support code", ex); }
    }
}
