package za.co.mawa.bes.service;

import java.time.LocalDate;
import java.util.List;

/** Fail closed: only exact test schema, explicitly local/dev profiles. */
public final class RecurringAutoDraftRules {
    private RecurringAutoDraftRules() {}
    public static boolean enabled(String[] profiles,String configured,String actual) {
        if (profiles==null || profiles.length==0 || configured==null || actual==null
                || !configured.matches("[A-Za-z0-9_-]{1,64}") || !configured.equals(actual)) return false;
        for (String p:profiles) if (!"local".equals(p) && !"dev".equals(p)) return false;
        return true;
    }

    public record LedgerPeriod(int index,String status,LocalDate start,LocalDate end,LocalDate invoiceDate,LocalDate dueDate) {}
    public record Decision(int index,String status) {}

    /** Validate the immutable anchored ledger; never skip or create beyond an unissued period. */
    public static Decision next(ResellerRecurringBillingTerms terms,List<LedgerPeriod> ledger,LocalDate today) {
        if (terms==null || ledger==null || today==null) throw new IllegalArgumentException("Billing inputs required");
        int index=0;
        String pending=null;
        for (LedgerPeriod row:ledger) {
            if (row==null || row.index()!=index || pending!=null)
                throw new IllegalStateException("Non-contiguous billing ledger or unfinished earlier period");
            var expected=terms.period(index);
            if (!expected.start().equals(row.start()) || !expected.end().equals(row.end())
                    || !expected.invoiceDate().equals(row.invoiceDate()) || !expected.dueDate().equals(row.dueDate()))
                throw new IllegalStateException("Billing period does not match approved schedule");
            if ("LOCAL_ISSUED".equals(row.status())) { index++; continue; }
            if (!"DRAFT_CREATED".equals(row.status()) && !"PREPARED_NOT_POSTED".equals(row.status()))
                throw new IllegalStateException("Unrecognised billing period");
            pending=row.status();
        }
        if ("DRAFT_CREATED".equals(pending)) return new Decision(index,"AWAITING_ISSUE");
        if (terms.period(index).invoiceDate().isAfter(today)) return new Decision(index,"NOT_DUE");
        return new Decision(index,"DUE");
    }
}
