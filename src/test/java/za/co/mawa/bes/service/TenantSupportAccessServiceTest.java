package za.co.mawa.bes.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.entity.access.TenantSupportGrantEntity;
import za.co.mawa.bes.repository.access.TenantSupportGrantRepository;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** MWE-292: isolated unit tests; Xray MWE-293 remains unexecuted pending integration testing. */
@ExtendWith(MockitoExtension.class)
class TenantSupportAccessServiceTest {
    @Mock TenantSupportGrantRepository repository;
    @Mock UserAccessService access;
    private TenantSupportAccessService service;
    private final List<TenantSupportGrantEntity> stored = new ArrayList<>();

    @BeforeEach
    void setup() {
        TenantContext.setCurrentTenant("tenant-a");
        UserContext.setCurrentUser("local-owner");
        UserContext.setPlatformSession(false);
        service = new TenantSupportAccessService(repository, access, "strong-nonproduction-key");
        lenient().when(repository.findByRevokedAtIsNullOrderByCreatedAtDesc()).thenAnswer(inv ->
                stored.stream().filter(g -> g.getRevokedAt() == null).toList());
        lenient().when(repository.saveAndFlush(any(TenantSupportGrantEntity.class)))
                .thenAnswer(inv -> { TenantSupportGrantEntity g = inv.getArgument(0); stored.add(g); return g; });
        lenient().when(repository.save(any(TenantSupportGrantEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(repository.findById(anyString())).thenAnswer(inv -> stored.stream()
                .filter(g -> g.getId().equals(inv.getArgument(0))).findFirst());
    }

    @AfterEach void clear() { TenantContext.clear(); UserContext.clear(); }

    @Test
    void defaultClosedAndPlatformCannotOpen() {
        assertEquals("CLOSED", service.status().get("status"));
        assertThrows(SecurityException.class, () -> service.authoriseHandoff(null));
        UserContext.setPlatformSession(true);
        assertThrows(SecurityException.class, () -> service.openWindow(30));
        assertThrows(SecurityException.class, service::issueOtp);
    }

    @Test
    void windowsAcceptOnlyListedDurationsAndRevokeActiveSessions() {
        assertThrows(IllegalArgumentException.class, () -> service.openWindow(5));
        Map<String, Object> status = service.openWindow(15);
        assertEquals("OPEN", status.get("status"));
        TenantSupportAccessService.AuthorisedGrant grant = service.authoriseHandoff(null);
        service.assertActiveSession(grant.id(), grant.sessionExpiresAt());
        service.close();
        assertThrows(SecurityException.class, () -> service.authoriseHandoff(null));
        assertThrows(SecurityException.class,
                () -> service.assertActiveSession(grant.id(), grant.sessionExpiresAt()));
    }

    @Test
    void otpIsOneTimeAndDoesNotReappearInStatus() {
        String otp = service.issueOtp().get("otp").toString();
        assertTrue(otp.matches("[0-9]{8}"));
        assertEquals("OTP_ISSUED", service.status().get("status"));
        TenantSupportGrantEntity row = stored.get(0);
        assertNotNull(row.getOtpHash());
        assertFalse(row.getOtpHash().contains(otp));
        when(repository.consumeOtp(eq(row.getId()), any(Date.class), any(Date.class)))
                .thenAnswer(inv -> {
                    if (row.getConsumedAt() != null) return 0;
                    row.setConsumedAt(inv.getArgument(1));
                    row.setSessionExpiresAt(inv.getArgument(2));
                    return 1;
                });
        TenantSupportAccessService.AuthorisedGrant granted = service.authoriseHandoff(otp);
        assertEquals("ACTIVE_SESSION", service.status().get("status"));
        assertFalse(service.status().containsKey("otp"));
        service.assertActiveSession(granted.id(), granted.sessionExpiresAt());
        assertThrows(SecurityException.class, () -> service.authoriseHandoff(otp));
        service.close();
        assertThrows(SecurityException.class, () -> service.assertActiveSession(granted.id(), granted.sessionExpiresAt()));
    }

    @Test
    void invalidCodeCannotProduceToken() {
        String otp = service.issueOtp().get("otp").toString();
        String wrong = otp.equals("00000000") ? "00000001" : "00000000";
        assertThrows(SecurityException.class, () -> service.authoriseHandoff(wrong));
        verify(repository).recordInvalidAttempt(eq(stored.get(0).getId()), any(Date.class));
        verify(repository, never()).consumeOtp(anyString(), any(Date.class), any(Date.class));
    }

    @Test
    void expiredWindowOrUnknownGrantFailsClosed() {
        assertThrows(SecurityException.class, () -> service.assertActiveSession("nonexistent", System.currentTimeMillis() + 60000));
        service.openWindow(15);
        TenantSupportAccessService.AuthorisedGrant grant = service.authoriseHandoff(null);
        assertThrows(SecurityException.class,
                () -> service.assertActiveSession(grant.id(), System.currentTimeMillis() - 1));
    }
}
