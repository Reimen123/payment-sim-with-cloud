package lv.practice.paymentsim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.Map;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class PaymentServiceTest {

    private static PaymentRequest request(String acquirer) {
        return new PaymentRequest(1000L, "EUR", acquirer,
                new Party("Anna Berzina", "LV80BANK0000435195001"),
                new Party("Nordic Travel AS", "NO9386011117947"),
                "INV-1", null);
    }

    @Test
    void approvedPaymentIsStoredAndCounted() {
        AcquirerClient acquirer = mock(AcquirerClient.class);
        when(acquirer.authorize(anyString(), anyLong())).thenReturn(new AcquirerClient.Result(true, 50));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PaymentService service = new PaymentService(acquirer, registry);

        Payment payment = service.process(request("acq-a"));

        assertEquals("APPROVED", payment.status());
        assertEquals("NO9386011117947", payment.creditor().iban());
        assertTrue(service.find(payment.id()).isPresent());
        assertEquals(1.0, registry.counter("payments.processed", "outcome", "APPROVED").count());
    }

    @Test
    void declinedPaymentIsReportedAsDeclined() {
        AcquirerClient acquirer = mock(AcquirerClient.class);
        when(acquirer.authorize(anyString(), anyLong())).thenReturn(new AcquirerClient.Result(false, 80));
        PaymentService service = new PaymentService(acquirer, new SimpleMeterRegistry());

        Payment payment = service.process(request("acq-b"));

        assertEquals("DECLINED", payment.status());
        assertEquals(0.0, service.stats().get("successRate"));
    }

    @Test
    void valueDateDefaultsToToday() {
        AcquirerClient acquirer = mock(AcquirerClient.class);
        when(acquirer.authorize(anyString(), anyLong())).thenReturn(new AcquirerClient.Result(true, 10));
        PaymentService service = new PaymentService(acquirer, new SimpleMeterRegistry());

        Payment payment = service.process(request("acq-a"));

        assertEquals(LocalDate.now(), payment.valueDate());
    }

    @Test
    @SuppressWarnings("unchecked")
    void statsAreBrokenDownPerAcquirer() {
        AcquirerClient acquirer = mock(AcquirerClient.class);
        when(acquirer.authorize(eq("acq-a"), anyLong())).thenReturn(new AcquirerClient.Result(true, 10));
        when(acquirer.authorize(eq("acq-b"), anyLong())).thenReturn(new AcquirerClient.Result(false, 10));
        PaymentService service = new PaymentService(acquirer, new SimpleMeterRegistry());

        service.process(request("acq-a"));
        service.process(request("acq-b"));

        Map<String, Object> byAcquirer = (Map<String, Object>) service.stats().get("byAcquirer");
        assertEquals(Map.of("total", 1L, "declined", 0L), byAcquirer.get("acq-a"));
        assertEquals(Map.of("total", 1L, "declined", 1L), byAcquirer.get("acq-b"));
    }
}
