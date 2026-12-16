package za.co.mawa.bes.xero;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import za.co.mawa.bes.service.v2.RecurringPaymentCaptureService;
import java.time.LocalDate;
import java.util.Map;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecurringXeroPaymentJournalTest {
    private final JdbcTemplate jdbc=mock(JdbcTemplate.class);
    private final RecurringPaymentCaptureService capture=mock(RecurringPaymentCaptureService.class);
    private final RecurringXeroPaymentJournal journal=new RecurringXeroPaymentJournal(jdbc,capture);
    private final RecurringXeroPostingJournal.Selection selection=new RecurringXeroPostingJournal.Selection("reseller","client","assignment",0,"invoice");
    private final Consumer<LocalDate> coverage=d->{};
    @Test void pendingOrRejectedCashupBlocksBeforeJournalAccess() {
        for(String status:java.util.List.of("SUBMITTED","AWAITING_DEPOSITS","REJECTED","CANCELLED","COMPLETED")) {
            when(capture.status(selection,"org","external","role",coverage)).thenReturn(Map.of("status","PAYMENT_CAPTURED_LOCAL","cashupStatus",status));
            assertThrows(IllegalStateException.class,()->journal.approved(selection,"org","external","role",coverage));
        }
        verifyNoInteractions(jdbc);
    }
    @Test void missingCapturedPaymentBlocksBeforeJournalAccess() {
        when(capture.status(selection,"org","external","role",coverage)).thenReturn(Map.of("status","PAYMENT_NOT_CAPTURED"));
        assertThrows(IllegalStateException.class,()->journal.approved(selection,"org","external","role",coverage));
        verifyNoInteractions(jdbc);
    }
}
