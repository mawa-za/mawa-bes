package za.co.mawa.bes.service.v2;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.service.UserAccessService;
import za.co.mawa.bes.xero.RecurringXeroPostingJournal;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecurringPaymentCaptureGuardTest {
    private static final String ORG="00000000-0000-4000-8000-000000000001";
    private static final String EXTERNAL="00000000-0000-4000-8000-000000000002";
    private final JdbcTemplate jdbc=mock(JdbcTemplate.class);
    private final RecurringXeroPostingJournal journal=mock(RecurringXeroPostingJournal.class);
    private final InvoicePaymentService payments=mock(InvoicePaymentService.class);
    private final BankTransactionService bank=mock(BankTransactionService.class);
    private final UserAccessService access=mock(UserAccessService.class);
    private final RecurringPaymentCaptureService service=new RecurringPaymentCaptureService(jdbc,journal,payments,bank,access);
    private final RecurringXeroPostingJournal.Selection selection=new RecurringXeroPostingJournal.Selection("reseller","client","assignment",0,"invoice");
    @BeforeEach void setup(){TenantContext.setCurrentTenant("reseller");UserContext.setCurrentUserId("operator");}
    @AfterEach void clear(){TenantContext.clear();UserContext.clear();}
    private void enable(String profile,String tenant,String pairs) {
        ReflectionTestUtils.setField(service,"enabled",true);ReflectionTestUtils.setField(service,"tenant",tenant);
        ReflectionTestUtils.setField(service,"profile",profile);ReflectionTestUtils.setField(service,"xeroEnabled",true);
        ReflectionTestUtils.setField(service,"xeroPairs",pairs);
        when(access.hasPermission(anyString(),eq("FINANCE"))).thenReturn(true);
        when(access.hasWorkcentreAccess("bank-transactions","FINANCE")).thenReturn(true);
    }
    private void attempt(boolean confirmed) {service.capture(selection,ORG,EXTERNAL,"FINANCE","DEP-00000001","a".repeat(64),"evidence",confirmed,d->fail("No coverage or financial work expected"));}
    private void noFinancialWork(){verifyNoInteractions(jdbc,journal,payments,bank);}
    @Test void defaultDisabled(){assertThrows(AccessDeniedException.class,()->attempt(true));noFinancialWork();}
    @Test void productionDenied(){enable("prod","reseller","reseller="+ORG);assertThrows(AccessDeniedException.class,()->attempt(true));noFinancialWork();}
    @Test void wrongTenantDenied(){enable("dev","another","reseller="+ORG);assertThrows(AccessDeniedException.class,()->attempt(true));noFinancialWork();}
    @Test void wrongXeroPairDenied(){enable("dev","reseller","other="+ORG);assertThrows(AccessDeniedException.class,()->attempt(true));noFinancialWork();}
    @Test void supportSessionDenied(){enable("dev","reseller","reseller="+ORG);UserContext.setSupportGrantId("support");assertThrows(AccessDeniedException.class,()->attempt(true));noFinancialWork();}
    @Test void missingPermissionDenied(){enable("dev","reseller","reseller="+ORG);when(access.hasPermission("reseller-recurring-billing-payment-capture-test","FINANCE")).thenReturn(false);assertThrows(AccessDeniedException.class,()->attempt(true));noFinancialWork();}
    @Test void explicitConfirmationRequired(){enable("dev","reseller","reseller="+ORG);assertThrows(IllegalArgumentException.class,()->attempt(false));noFinancialWork();}
    @Test void missingTransactionRejectedBeforeWrites(){enable("dev","reseller","reseller="+ORG);assertThrows(IllegalStateException.class,()->attempt(true));noFinancialWork();}
}
