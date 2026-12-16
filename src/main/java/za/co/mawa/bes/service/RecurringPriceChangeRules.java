package za.co.mawa.bes.service;
import java.time.LocalDate;
import java.util.List;
/** Future-only immutable price amendments; no changes to cycle or historic periods. */
public final class RecurringPriceChangeRules {
    private RecurringPriceChangeRules() {}
    public static LocalDate validate(ResellerRecurringBillingTerms terms,int index,Long price,LocalDate today,
                                      List<Integer> existing,List<Integer> approved) {
        if (price==null || price<=0 || price>1_000_000_000_000L) throw new IllegalArgumentException("Invalid price in cents");
        if (index<0 || index>1200) throw new IllegalArgumentException("Invalid period index");
        LocalDate start=terms.period(index).start();
        if (!start.isAfter(today)) throw new IllegalArgumentException("Price must start at a future service period boundary");
        if (existing.stream().anyMatch(i->i>=index)) throw new IllegalArgumentException("A prepared or issued period would be affected");
        if (approved.stream().anyMatch(i->i>=index)) throw new IllegalArgumentException("Price changes must follow existing approved changes");
        return start;
    }
}
