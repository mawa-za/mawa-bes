package za.co.mawa.bes.entity.access;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import java.util.Date;

/** Tenant-local consent record, never stored in the shared admin schema. */
@Entity
@Table(name = "tenant_support_grant")
@Getter @Setter
public class TenantSupportGrantEntity {
    @Id @Column(length = 36) private String id;
    @Column(name = "grant_mode", nullable = false, length = 12) private String mode;
    @Column(name = "otp_hash", length = 64) private String otpHash;
    @Column(name = "issued_by", nullable = false, length = 255) private String issuedBy;
    @Temporal(TemporalType.TIMESTAMP) @Column(name = "created_at", nullable = false) private Date createdAt;
    @Temporal(TemporalType.TIMESTAMP) @Column(name = "expires_at", nullable = false) private Date expiresAt;
    @Temporal(TemporalType.TIMESTAMP) @Column(name = "session_expires_at", nullable = false) private Date sessionExpiresAt;
    @Temporal(TemporalType.TIMESTAMP) @Column(name = "consumed_at") private Date consumedAt;
    @Temporal(TemporalType.TIMESTAMP) @Column(name = "revoked_at") private Date revokedAt;
    @Column(name = "failed_attempts", nullable = false) private int failedAttempts;
}
