package za.co.mawa.bes.service;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
/** Actual calendar days, effective date inclusive, round net once before VAT. */
public final class RecurringProrationRules {
    private RecurringProrationRules() {}
    private static void price(Long cents) {
        if(cents==null || cents<=0 || cents>1_000_000_000_000L) throw new IllegalArgumentException("Invalid price in cents");
    }
    public static LocalDate validate(ResellerRecurringBillingTerms terms,int index,Long cents,LocalDate effective,LocalDate today,List<Integer> existing,List<Integer> approved,boolean enabled) {
        price(cents);
        var period=terms.period(index);
        LocalDate date=effective==null?period.start():effective;
        if(date.isBefore(period.start()) || date.isAfter(period.end()) || !date.isAfter(today)) throw new IllegalArgumentException("Effective date must be future and inside selected period");
        if(!date.equals(period.start()) && (!enabled || terms.advance())) throw new IllegalArgumentException("Mid-period price changes disabled");
        if(existing.stream().anyMatch(i->i>=index)) throw new IllegalArgumentException("A prepared or issued period would be affected");
        if(approved.stream().anyMatch(i->i>=index)) throw new IllegalArgumentException("Price changes must follow existing approved changes");
        return date;
    }
    public static long blend(ResellerRecurringBillingTerms.BillingPeriod period,LocalDate effective,long before,long after) {
        return breakdown(period, effective, before, after).netCents();
    }

    /** Single source for the charged net amount and the explanation snapshotted on the invoice. */
    public record Breakdown(LocalDate start, LocalDate end, LocalDate effective,
                            long oldDays, long newDays, long beforeCents, long afterCents, long netCents) {
        public long totalDays() { return oldDays + newDays; }
        public String invoiceNote() {
            if (oldDays == 0) return null; // Boundary change is not prorated.
            return "Price proration (excl. VAT)\n"
                + start + " to " + effective.minusDays(1) + ": " + oldDays + "/" + totalDays()
                + " days x " + money(beforeCents) + "\n"
                + effective + " to " + end + ": " + newDays + "/" + totalDays()
                + " days x " + money(afterCents) + "\n"
                + "Prorated net: " + money(netCents);
        }
    }

    private static String money(long cents) {
        return "R" + BigDecimal.valueOf(cents, 2).toPlainString();
    }

    public static Breakdown breakdown(ResellerRecurringBillingTerms.BillingPeriod period,
                                      LocalDate effective, long before, long after) {
        price(before); price(after);
        if(effective==null || effective.isBefore(period.start()) || effective.isAfter(period.end()))
            throw new IllegalArgumentException("Effective date outside service period");
        long days=ChronoUnit.DAYS.between(period.start(),period.end())+1;
        long oldDays=ChronoUnit.DAYS.between(period.start(),effective);
        long net=BigDecimal.valueOf(before).multiply(BigDecimal.valueOf(oldDays))
            .add(BigDecimal.valueOf(after).multiply(BigDecimal.valueOf(days-oldDays)))
            .divide(BigDecimal.valueOf(days),0,RoundingMode.HALF_UP).longValueExact();
        return new Breakdown(period.start(), period.end(), effective, oldDays, days-oldDays, before, after, net);
    }

    /** Old unissued drafts have no note. A non-empty conflicting note requires reconciliation. */
    public static boolean matchesOrLegacy(String existing, String expected) {
        return existing == null || existing.isBlank() || java.util.Objects.equals(existing, expected);
    }
}
