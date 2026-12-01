package za.co.mawa.bes.configuration.jwt;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import org.springframework.stereotype.Service;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.service.JwtUserDetailsService;

import java.util.HashMap;
import java.util.Map;

@Service
public class JwtRefreshService {
    /** Safe validation category for operations; the API response stays generic. */
    public static final class RefreshSessionRejected extends JwtException {
        private final String reason;

        public RefreshSessionRejected(String reason) {
            super("Refresh session rejected");
            this.reason = reason;
        }

        public String reason() { return reason; }
    }

    private final JwtTokenUtil jwtTokenUtil;
    private final JwtUserDetailsService jwtUserDetailsService;
    private final za.co.mawa.bes.service.TenantSupportAccessService tenantSupportAccess;
    public JwtRefreshService(
            JwtTokenUtil jwtTokenUtil,
            JwtUserDetailsService jwtUserDetailsService,
            za.co.mawa.bes.service.TenantSupportAccessService tenantSupportAccess
    ) {
        this.jwtTokenUtil = jwtTokenUtil;
        this.jwtUserDetailsService = jwtUserDetailsService;
        this.tenantSupportAccess = tenantSupportAccess;
    }

    public JwtResponse refresh(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new IllegalArgumentException("Refresh token is required");
        }

        // Expired, malformed and incorrectly signed refresh tokens are rejected.
        Claims existingClaims = jwtTokenUtil.getClaimFromToken(refreshToken, claims -> claims);

        String username = existingClaims.getSubject();
        String tenantId = existingClaims.get("tenant-id", String.class);
        if (tenantId == null || tenantId.isBlank()) {
            throw new RefreshSessionRejected("MISSING_TENANT");
        }

        String previousTenant = TenantContext.getCurrentTenant();
        try {
            // Refresh is a public endpoint, so JwtRequestFilter intentionally does not
            // establish tenant context. Set it before loading the tenant-scoped user.
            TenantContext.setCurrentTenant(tenantId);
            if (Boolean.TRUE.equals(existingClaims.get("platform_session", Boolean.class))) {
                Object platformExpiry = existingClaims.get("access_expires_at");
                if (platformExpiry instanceof Number n && n.longValue() > 0
                        && n.longValue() <= System.currentTimeMillis()) {
                    throw new RefreshSessionRejected("PLATFORM_ACCESS_EXPIRED");
                }
                Object grantId = existingClaims.get("support_grant_id");
                Object end = existingClaims.get("support_expires_at");
                try {
                    tenantSupportAccess.assertActiveSession(grantId == null ? null : grantId.toString(),
                            end instanceof Number n ? n.longValue() : 0L);
                } catch (SecurityException ex) {
                    throw new RefreshSessionRejected("TENANT_SUPPORT_CLOSED");
                }
            }
            JwtUserDetailsService.AccessTokenUser authenticatedUser =
                    jwtUserDetailsService.loadAccessTokenUser(username);
            String claimFailure = jwtTokenUtil.refreshTokenValidationFailure(
                    existingClaims, authenticatedUser.userDetails());
            if (claimFailure != null) {
                throw new RefreshSessionRejected(claimFailure);
            }
            if (!jwtTokenUtil.isIssuedAfterPasswordChange(
                    existingClaims, authenticatedUser.passwordChangedAt())) {
                throw new RefreshSessionRejected("PASSWORD_CHANGED");
            }
            Map<String, Object> sessionClaims = new HashMap<>(existingClaims);
            sessionClaims.remove(Claims.SUBJECT);
            sessionClaims.remove(Claims.AUDIENCE);
            sessionClaims.remove(Claims.ISSUED_AT);
            sessionClaims.remove(Claims.EXPIRATION);
            sessionClaims.remove(Claims.NOT_BEFORE);
            sessionClaims.remove(Claims.ID);
            sessionClaims.remove("token_type");
            sessionClaims.remove("tenant-id");

            // Preserve platform/test access policy claims when rotating tokens.
            // Without this, a platform or QA session could silently become an
            // unrestricted SYSTEM session after the first token refresh.
            String newAccessToken = jwtTokenUtil.generateToken(username, tenantId, sessionClaims);
            String newRefreshToken = jwtTokenUtil.generateRefreshToken(username, tenantId, sessionClaims);
            return new JwtResponse(newAccessToken, newRefreshToken);
        } finally {
            if (previousTenant == null || previousTenant.isBlank()) {
                TenantContext.clear();
            } else {
                TenantContext.setCurrentTenant(previousTenant);
            }
        }
    }
}
