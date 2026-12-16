package za.co.mawa.bes.xero;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertTrue;
class RecurringXeroPostingRulesTest {
    @Test void pureRulesAndStrictReadback() throws Exception {
        assertTrue(RecurringXeroVerification.run() > 200);
    }
}
