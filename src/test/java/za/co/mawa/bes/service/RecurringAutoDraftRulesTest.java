package za.co.mawa.bes.service;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static za.co.mawa.bes.service.RecurringAutoDraftRules.*;

class RecurringAutoDraftRulesTest {
    private final ResellerRecurringBillingTerms terms=new ResellerRecurringBillingTerms("Service","MONTHLY",250000L,LocalDate.of(2028,1,31),30);
    private LedgerPeriod row(int i,String status) {
        var p=terms.period(i);
        return new LedgerPeriod(i,status,p.start(),p.end(),p.invoiceDate(),p.dueDate());
    }
    @Test void exactTestTenantAndProfilesOnly() {
        assertTrue(enabled(new String[]{"dev"},"test-reseller","test-reseller"));
        assertFalse(enabled(new String[]{"dev","prod"},"test-reseller","test-reseller"));
        assertFalse(enabled(new String[]{"dev"},"test-reseller","other-reseller"));
        assertFalse(enabled(new String[]{"dev"},"*","*"));
        assertFalse(enabled(new String[]{},"test-reseller","test-reseller"));
    }
    @Test void waitsForDueDateAndUsesOriginalAnchor() {
        assertEquals(new Decision(0,"NOT_DUE"),next(terms,List.of(),LocalDate.of(2028,2,28)));
        assertEquals(new Decision(0,"DUE"),next(terms,List.of(),LocalDate.of(2028,2,29)));
        assertEquals(new Decision(1,"NOT_DUE"),next(terms,List.of(row(0,"LOCAL_ISSUED")),LocalDate.of(2028,3,30)));
        assertEquals(new Decision(1,"DUE"),next(terms,List.of(row(0,"LOCAL_ISSUED")),LocalDate.of(2028,3,31)));
    }
    @Test void resumesPreparedPeriodButDoesNotAdvanceDraft() {
        LocalDate now=LocalDate.of(2028,5,1);
        assertEquals(new Decision(0,"DUE"),next(terms,List.of(row(0,"PREPARED_NOT_POSTED")),now));
        assertEquals(new Decision(0,"AWAITING_ISSUE"),next(terms,List.of(row(0,"DRAFT_CREATED")),now));
    }
    @Test void rejectsMissingEarlierPeriodOrUnfinishedHistory() {
        LocalDate now=LocalDate.of(2028,5,1);
        assertThrows(IllegalStateException.class,()->next(terms,List.of(row(1,"LOCAL_ISSUED")),now));
        assertThrows(IllegalStateException.class,()->next(terms,List.of(row(0,"DRAFT_CREATED"),row(1,"LOCAL_ISSUED")),now));
        assertThrows(IllegalStateException.class,()->next(terms,List.of(row(0,"UNKNOWN")),now));
    }
    @Test void rejectsChangedFinancialSchedule() {
        var p=terms.period(0);
        var changed=new LedgerPeriod(0,"PREPARED_NOT_POSTED",p.start(),p.end(),p.invoiceDate(),p.dueDate().plusDays(1));
        assertThrows(IllegalStateException.class,()->next(terms,List.of(changed),LocalDate.of(2028,5,1)));
    }
}
