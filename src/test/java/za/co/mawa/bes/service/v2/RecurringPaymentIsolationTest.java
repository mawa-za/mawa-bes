package za.co.mawa.bes.service.v2;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import za.co.mawa.bes.dto.v2.invoice.CaptureInvoicePaymentDto;
import za.co.mawa.bes.entity.InvoiceEntity;
import za.co.mawa.bes.entity.InvoicePaymentEntity;
import za.co.mawa.bes.entity.v2.ReceiptAllocationEntity;
import za.co.mawa.bes.entity.v2.ReceiptEntity;
import za.co.mawa.bes.enums.ReceiptAllocationType;
import za.co.mawa.bes.enums.ReceiptStatus;
import za.co.mawa.bes.repository.InvoiceRepository;
import za.co.mawa.bes.repository.InvoicePaymentRepository;
import za.co.mawa.bes.repository.v2.PaymentBatchRepository;
import za.co.mawa.bes.repository.v2.ReceiptRepository;
import za.co.mawa.bes.repository.v2.ReceiptAllocationRepository;
import za.co.mawa.bes.xero.XeroInvoiceQueueService;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecurringPaymentIsolationTest {
    private InvoiceEntity recurring() {
        var invoice=new InvoiceEntity(); invoice.setId("invoice-1");
        invoice.setSourceType(za.co.mawa.bes.service.InvoiceService.RECURRING_SOURCE);
        invoice.setStatus("ISSUED"); invoice.setBalanceCents(287500L); invoice.setTotalCents(287500L);
        return invoice;
    }
    @Test void ordinaryInvoicePaymentCannotUseRecurringSource() {
        var invoices=mock(InvoiceRepository.class); var invoicePayments=mock(InvoicePaymentRepository.class);
        var batches=mock(PaymentBatchRepository.class); var receipts=mock(ReceiptRepository.class);
        var numbers=mock(NumberAllocationService.class); var queue=mock(XeroInvoiceQueueService.class);
        var service=new InvoicePaymentService(invoices,invoicePayments,batches,receipts,mock(ReceiptService.class),
                mock(ReceiptMapper.class),mock(OnlineCashupService.class),mock(CardTerminalService.class),numbers,queue,
                mock(BankTransactionService.class),mock(BankDepositVerificationPolicyService.class));
        when(invoices.findByIdForUpdate("invoice-1")).thenReturn(Optional.of(recurring()));
        var dto=new CaptureInvoicePaymentDto(); dto.setAmountCents(287500L);dto.setPaymentMethod("EFT");
        assertThrows(IllegalStateException.class,()->service.capturePayment("invoice-1",dto));
        verifyNoInteractions(invoicePayments,batches,receipts,numbers,queue);
    }
    @Test void ordinaryCancellationRejectsRecurringPaymentBeforeReceiptMutation() {
        var receipts=mock(ReceiptRepository.class);var allocations=mock(ReceiptAllocationRepository.class);
        var payments=mock(InvoicePaymentRepository.class);var invoices=mock(InvoiceRepository.class);
        var queue=mock(XeroInvoiceQueueService.class);
        var service=new ReceiptService(receipts,allocations,mock(ReceiptMapper.class),mock(JdbcTemplate.class),
                mock(MembershipPremiumService.class),payments,invoices,queue);
        var receipt=new ReceiptEntity();receipt.setId("receipt-1");receipt.setStatus(ReceiptStatus.POSTED);
        when(receipts.findById("receipt-1")).thenReturn(Optional.of(receipt));
        when(allocations.findByReceiptId("receipt-1")).thenReturn(List.of());
        when(payments.findByReceiptId("receipt-1")).thenReturn(List.of(InvoicePaymentEntity.builder().invoice(recurring()).build()));
        assertThrows(IllegalStateException.class,()->service.cancelReceipt("receipt-1","reason","operator"));
        assertEquals(ReceiptStatus.POSTED,receipt.getStatus());
        verify(receipts,never()).save(any());verify(payments,never()).save(any());verifyNoInteractions(queue);
    }
    @Test void allocationOnlyRecurringReceiptCannotBeCancelled() {
        var receipts=mock(ReceiptRepository.class);var allocations=mock(ReceiptAllocationRepository.class);
        var payments=mock(InvoicePaymentRepository.class);var invoices=mock(InvoiceRepository.class);
        var queue=mock(XeroInvoiceQueueService.class);
        var service=new ReceiptService(receipts,allocations,mock(ReceiptMapper.class),mock(JdbcTemplate.class),
                mock(MembershipPremiumService.class),payments,invoices,queue);
        var receipt=new ReceiptEntity();receipt.setId("receipt-1");receipt.setStatus(ReceiptStatus.POSTED);
        var allocation=new ReceiptAllocationEntity();allocation.setAllocationType(ReceiptAllocationType.INVOICE);allocation.setReferenceId("invoice-1");
        when(receipts.findById("receipt-1")).thenReturn(Optional.of(receipt));
        when(allocations.findByReceiptId("receipt-1")).thenReturn(List.of(allocation));
        when(payments.findByReceiptId("receipt-1")).thenReturn(List.of());
        when(invoices.findById("invoice-1")).thenReturn(Optional.of(recurring()));
        assertThrows(IllegalStateException.class,()->service.cancelReceipt("receipt-1","reason","operator"));
        assertEquals(ReceiptStatus.POSTED,receipt.getStatus());verify(receipts,never()).save(any());verifyNoInteractions(queue);
    }
}
