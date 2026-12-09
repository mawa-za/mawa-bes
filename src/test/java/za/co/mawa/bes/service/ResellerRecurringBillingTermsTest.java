package za.co.mawa.bes.service;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ResellerRecurringBillingTermsTest {
    @Test void allFrequenciesAndMonthEnd() {
        LocalDate start = LocalDate.of(2028, 1, 31);
        String[] cycles = {"MONTHLY", "QUARTERLY", "SEMI_ANNUAL", "ANNUAL"};
        int[] months = {1, 3, 6, 12};
        for (int i = 0; i < cycles.length; i++) {
            var terms = new ResellerRecurringBillingTerms("Service", cycles[i], 10000L, start, 30);
            assertEquals(start.plusMonths(months[i]), terms.nextBoundary());
            assertEquals(start.plusMonths(months[i]).minusDays(1), terms.periodEnd());
            assertEquals(start.plusMonths(months[i]).plusDays(30), terms.previewDueDate());
        }
        assertEquals(LocalDate.of(2028, 2, 29), new ResellerRecurringBillingTerms("Service", "MONTHLY", 10000L, start, 30).nextBoundary());
    }
    @Test void rejectsInvalidPriceAndCycle() {
        LocalDate start = LocalDate.of(2028, 1, 31);
        assertThrows(IllegalArgumentException.class, () -> new ResellerRecurringBillingTerms("Service", "MONTHLY", -1L, start, 30));
        assertThrows(IllegalArgumentException.class, () -> new ResellerRecurringBillingTerms("Service", "INVALID", 100L, start, 30));
    }
    @Test void preservesOriginalAnchorAcrossClampedMonths() {
        var terms = new ResellerRecurringBillingTerms("Service", "MONTHLY", 10000L, LocalDate.of(2028, 1, 31), 30);
        assertEquals(LocalDate.of(2028, 2, 29), terms.period(1).start());
        assertEquals(LocalDate.of(2028, 3, 30), terms.period(1).end());
        assertEquals(LocalDate.of(2028, 3, 31), terms.period(2).start());
        assertEquals(LocalDate.of(2028, 4, 30), terms.period(1).dueDate());
        assertEquals(terms.period(1).end().plusDays(1), terms.period(2).start());
    }
    @Test void annualLeapAnchorAndInvalidIndices() {
        var terms = new ResellerRecurringBillingTerms("Service", "ANNUAL", 10000L, LocalDate.of(2028, 2, 29), 0);
        assertEquals(LocalDate.of(2029, 2, 28), terms.period(1).start());
        assertEquals(LocalDate.of(2032, 2, 29), terms.period(4).start());
        assertEquals(terms.period(4).invoiceDate(), terms.period(4).dueDate());
        assertThrows(IllegalArgumentException.class, () -> terms.period(-1));
        assertThrows(IllegalArgumentException.class, () -> terms.period(1201));
    }
}
