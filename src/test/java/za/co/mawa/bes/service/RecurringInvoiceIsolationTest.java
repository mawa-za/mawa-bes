package za.co.mawa.bes.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import za.co.mawa.bes.entity.InvoiceEntity;
import za.co.mawa.bes.repository.InvoiceRepository;
import za.co.mawa.bes.utils.TransactionType;
import za.co.mawa.bes.xero.XeroInvoiceQueueService;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecurringInvoiceIsolationTest {
    private final InvoiceService service = new InvoiceService();
    private final InvoiceRepository repository = mock(InvoiceRepository.class);
    private final NumberRangeService numbers = mock(NumberRangeService.class);
    private final XeroInvoiceQueueService queue = mock(XeroInvoiceQueueService.class);

    @BeforeEach void setup() throws Exception {
        ReflectionTestUtils.setField(service, "invoiceRepository", repository);
        ReflectionTestUtils.setField(service, "numberRangeService", numbers);
        ReflectionTestUtils.setField(service, "xeroInvoiceQueueService", queue);
        when(numbers.generateNumber(TransactionType.INVOICE)).thenReturn("INV-1");
    }

    private InvoiceEntity recurring() {
        InvoiceEntity invoice = new InvoiceEntity();
        invoice.setSourceType(InvoiceService.RECURRING_SOURCE);
        invoice.setSourceId("period-reference");
        invoice.setTotalCents(287500L);
        invoice.setStatus("DRAFT");
        return invoice;
    }

    @Test void recurringDraftUsesExistingNumberRangeWithoutQueue() throws Exception {
        InvoiceEntity invoice = recurring();
        when(repository.saveAndFlush(invoice)).thenReturn(invoice);
        assertSame(invoice, service.createRecurringDraft(invoice));
        assertEquals("INV-1", invoice.getInvoiceNo());
        assertEquals(287500L, invoice.getBalanceCents().longValue());
        verify(numbers).generateNumber(TransactionType.INVOICE);
        verifyNoInteractions(queue);
    }

    @Test void normalInvoiceRetainsExistingQueueBehaviour() {
        InvoiceEntity invoice = new InvoiceEntity();
        when(repository.save(invoice)).thenReturn(invoice);
        service.createInvoice(invoice);
        verify(queue).queueInvoiceIfEnabled(invoice);
    }

    @Test void normalCreateCannotForgeRecurringSource() {
        assertThrows(IllegalArgumentException.class, () -> service.createInvoice(recurring()));
        verifyNoInteractions(repository, queue, numbers);
    }

    @Test void recurringInvoiceCannotBeEditedOrDeletedViaGenericService() {
        InvoiceEntity invoice = recurring();
        when(repository.findById("invoice-id")).thenReturn(Optional.of(invoice));
        assertThrows(IllegalStateException.class, () -> service.updateInvoice("invoice-id", new InvoiceEntity()));
        assertThrows(IllegalStateException.class, () -> service.deleteInvoice("invoice-id"));
        verify(repository, never()).deleteById(anyString());
        verifyNoInteractions(queue);
    }

    @Test void xeroQueueEntryPointsRejectRecurringInvoices() {
        XeroInvoiceQueueService realQueue = new XeroInvoiceQueueService();
        InvoiceEntity invoice = recurring();
        invoice.setId("invoice-id");
        assertDoesNotThrow(() -> realQueue.queueInvoiceIfEnabled(invoice));
        assertThrows(IllegalStateException.class, () -> realQueue.queueExplicitInvoice(invoice));
        assertThrows(IllegalStateException.class, () -> realQueue.queueInvoice(invoice));
    }
}
