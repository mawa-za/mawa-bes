package za.co.mawa.bes.service;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RecurringRetailAdvanceTest {
    private static final LocalDate START = LocalDate.of(2028,1,31);
    private ResellerRecurringBillingTerms terms(String cycle,String timing,int terms){
        return new ResellerRecurringBillingTerms("Service",cycle,1500L,START,terms,timing);
    }
    @Test void onlyInvoiceAndDueDatesChangeAcrossAllFrequencies(){
        for(String cycle:List.of("MONTHLY","QUARTERLY","SEMI_ANNUAL","ANNUAL")){
            var advance=terms(cycle,"ADVANCE_FIXED",30);
            var arrears=terms(cycle,"ARREARS",30);
            for(int i=0;i<24;i++){
                var a=advance.period(i);var r=arrears.period(i);
                assertEquals(r.start(),a.start());assertEquals(r.end(),a.end());
                assertEquals(a.start(),a.invoiceDate());assertEquals(a.start().plusDays(30),a.dueDate());
                assertEquals(r.end().plusDays(1),r.invoiceDate());
            }
            assertEquals(arrears.nextBoundary(),advance.nextBoundary());
        }
    }
    @Test void legacyDefaultsToArrearsAndInvalidTimingFails(){
        assertFalse(new ResellerRecurringBillingTerms("Service","MONTHLY",1500L,START,30).advance());
        assertFalse(terms("MONTHLY",null,30).advance());
        assertThrows(IllegalArgumentException.class,()->terms("MONTHLY","UNKNOWN",30));
    }
    @Test void dueOnStartAndUnissuedPeriodDoesNotAdvance(){
        var t=terms("MONTHLY","ADVANCE_FIXED",0);
        var p=t.period(0);
        assertEquals(START,p.dueDate());
        assertEquals("NOT_DUE",RecurringAutoDraftRules.next(t,List.of(),START.minusDays(1)).status());
        assertEquals("DUE",RecurringAutoDraftRules.next(t,List.of(),START).status());
        var draft=new RecurringAutoDraftRules.LedgerPeriod(0,"DRAFT_CREATED",p.start(),p.end(),p.invoiceDate(),p.dueDate());
        assertEquals("AWAITING_ISSUE",RecurringAutoDraftRules.next(t,List.of(draft),START.plusMonths(2)).status());
        var issued=new RecurringAutoDraftRules.LedgerPeriod(0,"LOCAL_ISSUED",p.start(),p.end(),p.invoiceDate(),p.dueDate());
        assertEquals(new RecurringAutoDraftRules.Decision(1,"DUE"),RecurringAutoDraftRules.next(t,List.of(issued),LocalDate.of(2028,2,29)));
        assertThrows(IllegalStateException.class,()->RecurringAutoDraftRules.next(terms("MONTHLY","ARREARS",0),List.of(issued),START));
    }
    @Test void advancePriceChangeRequiresFutureUnpreparedPeriodBoundary(){
        var t=terms("MONTHLY","ADVANCE_FIXED",30);
        assertEquals(START,RecurringProrationRules.validate(t,0,2000L,START,START.minusDays(1),List.of(),List.of(),true));
        assertThrows(IllegalArgumentException.class,()->RecurringProrationRules.validate(t,0,2000L,START.plusDays(1),START.minusDays(1),List.of(),List.of(),true));
        assertThrows(IllegalArgumentException.class,()->RecurringProrationRules.validate(t,0,2000L,START,START.minusDays(1),List.of(0),List.of(),true));
        assertThrows(IllegalArgumentException.class,()->RecurringProrationRules.validate(t,0,2000L,START,START,List.of(),List.of(),true));
    }
}
