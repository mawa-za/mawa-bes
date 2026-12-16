package za.co.mawa.bes.xero;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.configuration.context.UserContext;
import za.co.mawa.bes.service.UserAccessService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecurringXeroPostingServiceGuardTest {
    private static final String ORG="00000000-0000-4000-8000-000000000001";
    private static final String HASH="a".repeat(64);
    private final RecurringXeroPostingJournal journal=mock(RecurringXeroPostingJournal.class);
    private final XeroAccountingConfigurationService accounting=mock(XeroAccountingConfigurationService.class);
    private final XeroIntegrationSettingsService settings=mock(XeroIntegrationSettingsService.class);
    private final XeroAuthService auth=mock(XeroAuthService.class);
    private final XeroInvoicePushService transport=mock(XeroInvoicePushService.class);
    private final UserAccessService access=mock(UserAccessService.class);
    private final RecurringXeroPostingService service=new RecurringXeroPostingService(journal,accounting,settings,auth,transport,access,new ObjectMapper());
    private final RecurringXeroPostingJournal.Selection selection=new RecurringXeroPostingJournal.Selection("reseller","client","assignment",0,"invoice-001");
    @BeforeEach void setup(){TenantContext.setCurrentTenant("reseller");UserContext.setCurrentUserId("operator");}
    @AfterEach void cleanup(){TenantContext.clear();UserContext.clear();}
    private void enable(String pairs,String profile){
        ReflectionTestUtils.setField(service,"enabled",true);ReflectionTestUtils.setField(service,"pairs",pairs);
        ReflectionTestUtils.setField(service,"profile",profile);
        when(auth.getXeroProperty("reseller",XeroUtils.XERO_TENANT_ID)).thenReturn(ORG);
    }
    @Test void defaultDisabledBeforeLedgerOrAuth(){
        assertThrows(AccessDeniedException.class,()->service.preview(selection,d->{}));
        verifyNoInteractions(journal,accounting,auth,transport);
    }
    @Test void productionProfileDenied(){
        enable("reseller="+ORG,"prod");
        assertThrows(AccessDeniedException.class,()->service.preview(selection,d->{}));
        verifyNoInteractions(journal,accounting,transport);
    }
    @Test void wrongPairDeniedBeforeLedger(){
        enable("other="+ORG,"dev");
        assertThrows(AccessDeniedException.class,()->service.preview(selection,d->{}));
        verifyNoInteractions(journal,accounting,transport);
    }
    @Test void existingReservationCannotReplay()throws Exception{
        enable("reseller="+ORG,"dev");
        when(journal.entry(selection)).thenReturn(new RecurringXeroPostingJournal.Entry(ORG,"account","OUTPUT","contact","snapshot",HASH,"key","{}","RESERVED",null,"WRITE_NOT_CONFIRMED"));
        var result=service.submit(selection,HASH,"evidence",d->fail("Existing reservation must not prepare a new write"));
        assertEquals("RESERVED",result.get("status"));assertEquals(false,result.get("creationRetryAllowed"));
        verifyNoInteractions(accounting,transport,settings);
        verify(journal).entry(selection);verifyNoMoreInteractions(journal);
    }
    @Test void badFingerprintCannotReserve(){
        enable("reseller="+ORG,"dev");
        assertThrows(IllegalArgumentException.class,()->service.submit(selection,"bad","evidence",d->{}));
        verifyNoInteractions(journal,accounting,transport);
    }
    @Test void supportSessionDenied(){
        enable("reseller="+ORG,"dev");UserContext.setSupportGrantId("support");
        assertThrows(AccessDeniedException.class,()->service.preview(selection,d->{}));
        verifyNoInteractions(journal,accounting,transport);
    }
}
