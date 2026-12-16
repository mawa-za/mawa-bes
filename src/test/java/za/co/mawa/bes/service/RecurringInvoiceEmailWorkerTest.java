package za.co.mawa.bes.service;

import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailSendException;
import org.springframework.test.util.ReflectionTestUtils;
import za.co.mawa.bes.configuration.context.TenantContext;
import za.co.mawa.bes.dto.TenantDto;
import za.co.mawa.bes.service.v2.BackgroundExecutionContextService;
import za.co.mawa.bes.xero.RecurringInvoiceEmailOutbox;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RecurringInvoiceEmailWorkerTest {
    private static final String TENANT="qa_tenant", TO="sink@example.invalid", ORG="00000000-0000-0000-0000-000000000001";
    private static final String SOURCE="recurring-invoice-test";
    private final TenantAdminService tenants=mock(TenantAdminService.class);
    private final TenantOutgoingEmailOutboxStore store=mock(TenantOutgoingEmailOutboxStore.class);
    private final SharedOutgoingEmailService mail=mock(SharedOutgoingEmailService.class);
    private final RecurringInvoiceEmailOutbox audit=mock(RecurringInvoiceEmailOutbox.class);
    private final BackgroundExecutionContextService background=mock(BackgroundExecutionContextService.class);

    @AfterEach void clear(){TenantContext.clear();}
    private OutgoingEmailQueueWorker worker(boolean enabled, String profile){
        var tenant=mock(TenantDto.class); when(tenant.getId()).thenReturn(TENANT);
        when(tenants.getAll()).thenReturn(List.of(tenant));
        var worker=new OutgoingEmailQueueWorker(tenants,background,store,mail,true,5);
        ReflectionTestUtils.setField(worker,"recurringEmailEnabled",enabled);
        ReflectionTestUtils.setField(worker,"recurringInvoiceMailEnabled",true);
        ReflectionTestUtils.setField(worker,"profile",profile);
        ReflectionTestUtils.setField(worker,"recurringTestTenant",TENANT);
        ReflectionTestUtils.setField(worker,"recurringTestRecipient",TO);
        ReflectionTestUtils.setField(worker,"recurringXeroEnabled",true);
        ReflectionTestUtils.setField(worker,"recurringXeroPairs",TENANT+"="+ORG);
        ReflectionTestUtils.setField(worker,"recurringEmailOutbox",audit);
        return worker;
    }
    private TenantOutgoingEmailOutboxStore.Lease lease(int attempt,String to,boolean cc)throws Exception{
        var mime=new MimeMessage(Session.getInstance(new Properties()));
        mime.setFrom(new InternetAddress("sender@example.invalid"));
        mime.setRecipient(Message.RecipientType.TO,new InternetAddress(to));
        if(cc)mime.setRecipient(Message.RecipientType.CC,new InternetAddress("cc@example.invalid"));
        mime.setSubject("TEST ONLY - Invoice INV-1");mime.setText("Test only");mime.saveChanges();
        var bytes=new ByteArrayOutputStream();mime.writeTo(bytes);
        var lease=new TenantOutgoingEmailOutboxStore.Lease("req1",SOURCE,bytes.toByteArray(),attempt,"token1");
        when(store.claimNext(5)).thenReturn(Optional.of(lease),Optional.empty());
        return lease;
    }
    @Test void disabledTestMailIsNeverDispatched()throws Exception{
        var lease=lease(1,TO,false);worker(false,"dev").dispatch();
        verifyNoInteractions(mail,audit);verify(store).failed(eq(lease),eq(true),eq(5),eq("RecurringTestMailBlockedOrUncertain"));
    }
    @Test void expiredLeaseNeverReplaysTheTransport()throws Exception{
        var lease=lease(2,TO,false);worker(true,"dev").dispatch();
        verifyNoInteractions(mail,audit);verify(store).failed(eq(lease),eq(true),eq(5),eq("RecurringTestMailBlockedOrUncertain"));
    }
    @Test void unexpectedRecipientIsRejectedBeforeTransport()throws Exception{
        var lease=lease(1,"wrong@example.invalid",false);worker(true,"dev").dispatch();
        verifyNoInteractions(mail,audit);verify(store).failed(eq(lease),eq(true),eq(5),eq("RecurringTestMailRecipientMismatch"));
    }
    @Test void additionalRecipientIsRejected()throws Exception{
        var lease=lease(1,TO,true);worker(true,"dev").dispatch();
        verifyNoInteractions(mail,audit);verify(store).failed(eq(lease),eq(true),eq(5),eq("RecurringTestMailRecipientMismatch"));
    }
    @Test void missingAuthorisationIsTerminal()throws Exception{
        var lease=lease(1,TO,false);
        when(audit.dispatchOrganisation("req1","token1",TO)).thenThrow(new IllegalStateException("missing"));
        worker(true,"dev").dispatch();verifyNoInteractions(mail);
        verify(store).failed(eq(lease),eq(true),eq(5),eq("IllegalStateException"));
    }
    @Test void mismatchedOrganisationIsRejected()throws Exception{
        var lease=lease(1,TO,false);
        when(audit.dispatchOrganisation("req1","token1",TO)).thenReturn("00000000-0000-0000-0000-000000000002");
        worker(true,"dev").dispatch();verifyNoInteractions(mail);
        verify(store).failed(eq(lease),eq(true),eq(5),eq("RecurringTestMailOrganisationBlocked"));
    }
    @Test void providerAcceptanceIsRecordedWithoutClaimingDelivery()throws Exception{
        var lease=lease(1,TO,false);
        when(audit.dispatchOrganisation("req1","token1",TO)).thenReturn(ORG);
        when(mail.sendPrepared(any(byte[].class),eq(SOURCE),eq("req1"))).thenReturn("provider-id");
        when(store.accepted(lease,"provider-id")).thenReturn(true);
        worker(true,"dev").dispatch();verify(mail).sendPrepared(any(byte[].class),eq(SOURCE),eq("req1"));
        verify(store).accepted(lease,"provider-id");assertNull(TenantContext.getCurrentTenant());
    }
    @Test void uncertainProviderFailureIsTerminalForTestMail()throws Exception{
        var lease=lease(1,TO,false);
        when(audit.dispatchOrganisation("req1","token1",TO)).thenReturn(ORG);
        when(mail.sendPrepared(any(byte[].class),eq(SOURCE),eq("req1"))).thenThrow(new MailSendException("uncertain"));
        worker(true,"dev").dispatch();verify(mail,times(1)).sendPrepared(any(byte[].class),eq(SOURCE),eq("req1"));
        verify(store).failed(eq(lease),eq(true),eq(5),eq("MailSendException"));
    }
}
