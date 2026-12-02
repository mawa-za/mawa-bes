package za.co.mawa.bes.repository.access;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import za.co.mawa.bes.entity.access.TenantSupportGrantEntity;
import java.util.Date;
import java.util.List;

public interface TenantSupportGrantRepository extends JpaRepository<TenantSupportGrantEntity, String> {
    List<TenantSupportGrantEntity> findByRevokedAtIsNullOrderByCreatedAtDesc();

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE TenantSupportGrantEntity g SET g.failedAttempts = g.failedAttempts + 1 " +
            "WHERE g.id = :id AND g.revokedAt IS NULL AND g.consumedAt IS NULL " +
            "AND g.expiresAt > :now AND g.failedAttempts < 5")
    int recordInvalidAttempt(@Param("id") String id, @Param("now") Date now);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE TenantSupportGrantEntity g SET g.consumedAt = :now, g.sessionExpiresAt = :sessionEnd " +
            "WHERE g.id = :id AND g.mode = 'OTP' AND g.consumedAt IS NULL " +
            "AND g.revokedAt IS NULL AND g.expiresAt > :now AND g.failedAttempts < 5")
    int consumeOtp(@Param("id") String id, @Param("now") Date now,
                   @Param("sessionEnd") Date sessionEnd);
}
