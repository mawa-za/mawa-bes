package za.co.mawa.bes.controller.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.service.TenantAdminService;
import za.co.mawa.bes.service.UserAccessService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ResellerLocalIssuanceGuardTest {
    private final TenantAdminService admin = mock(TenantAdminService.class);
    private final UserAccessService access = mock(UserAccessService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final Authentication actor = mock(Authentication.class);
    private final ResellerRecurringBillingControllerV2 controller =
        new ResellerRecurringBillingControllerV2(admin, access, new ObjectMapper(), jdbc);
    private final ResellerRecurringBillingControllerV2.LocalIssueRequest request =
        new ResellerRecurringBillingControllerV2.LocalIssueRequest("evidence", "invoice-id");

    @BeforeEach void setup() {
        TenantContext.setCurrentTenant("reseller");
        UserContext.setCurrentUserId("issuer-id");
        when(actor.isAuthenticated()).thenReturn(true);
        when(actor.getName()).thenReturn("issuer");
        when(access.hasPermission("reseller-recurring-billing-configure", "role")).thenReturn(true);
        when(access.hasPermission("reseller-recurring-billing-issue-local", "role")).thenReturn(true);
        when(admin.getResellerProfile("reseller")).thenReturn("{\"tenantId\":\"reseller\",\"status\":\"ACTIVE\",\"mayInvoiceClients\":true}");
        when(admin.getResellerAssignments("reseller", "issuer")).thenReturn("[{\"id\":\"assignment\",\"resellerTenantId\":\"reseller\",\"clientTenantId\":\"client\",\"status\":\"ACTIVE\",\"clientTenantStatus\":\"ACTIVE\",\"billingResponsibility\":\"RESELLER_TO_CLIENT\",\"primaryReseller\":true}]");
    }
    @AfterEach void cleanup() { TenantContext.clear(); UserContext.clear(); }
    private void enable() {
        ReflectionTestUtils.setField(controller, "draftEnabled", true);
        ReflectionTestUtils.setField(controller, "localIssueEnabled", true);
    }
    @Test void defaultDisabled() {
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
            () -> controller.issueLocal("client", 0, actor, "role", request)).getStatusCode());
        verifyNoInteractions(jdbc);
    }
    @Test void missingPermission() {
        enable();
        when(access.hasPermission("reseller-recurring-billing-issue-local", "role")).thenReturn(false);
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
            () -> controller.issueLocal("client", 0, actor, "role", request)).getStatusCode());
        verifyNoInteractions(jdbc);
    }
    @Test void invalidEvidenceAndPeriod() {
        enable();
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
            () -> controller.issueLocal("client", 0, actor, "role", new ResellerRecurringBillingControllerV2.LocalIssueRequest(" ", "invoice-id"))).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
            () -> controller.issueLocal("client", -1, actor, "role", request)).getStatusCode());
        verifyNoInteractions(jdbc);
    }
    @Test void noTransactionFailsBeforeWrite() {
        enable();
        assertThrows(IllegalStateException.class, () -> controller.issueLocal("client", 0, actor, "role", request));
        verifyNoInteractions(jdbc);
    }
    @Test void differentClientDenied() {
        enable();
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
            () -> controller.issueLocal("other-client", 0, actor, "role", request)).getStatusCode());
        verifyNoInteractions(jdbc);
    }
}
