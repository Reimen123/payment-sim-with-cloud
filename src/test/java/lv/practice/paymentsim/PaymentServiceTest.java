package lv.practice.paymentsim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.Map;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Starts the real application context with the default in-memory H2 database, so Flyway runs
 * migration V1 and the JPA mapping is exercised too. The acquirer is a Mockito mock.
 */
@SpringBootTest
class PaymentServiceTest {

    @Autowired
    private PaymentRepository repository;

    private AcquirerClient acquirer;
    private SimpleMeterRegistry registry;
    private PaymentService service;

    private static PaymentRequest request(String acquirer) {
        return new PaymentRequest(1000L, "EUR", acquirer,
                new Party("Anna Berzina", "LV80BANK0000435195001"),
                new Party("Nordic Travel AS", "NO9386011117947"),
                "INV-1", null);
    }

    private static AcquirerRouter router(AcquirerClient client) {
        return new AcquirerRouter(client, java.util.List.of("acq-a", "acq-b", "acq-c"), 2, 0,
                AcquirerRouter.defaultCircuitConfig());
    }

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        acquirer = mock(AcquirerClient.class);
        when(acquirer.authorize(anyString(), anyLong())).thenReturn(new AcquirerClient.Result(true, 50));
        registry = new SimpleMeterRegistry();
        service = new PaymentService(router(acquirer), repository, registry);
    }

    @Test
    void approvedPaymentIsStoredAndCounted() {
        Payment payment = service.process(request("acq-a"));

        assertEquals("APPROVED", payment.status());
        assertEquals("NO9386011117947", payment.creditor().iban());
        assertTrue(service.find(payment.id()).isPresent());
        assertEquals(1.0, registry.counter("payments.processed", "outcome", "APPROVED").count());
    }

    @Test
    void declinedPaymentIsReportedAsDeclined() {
        when(acquirer.authorize(anyString(), anyLong())).thenReturn(new AcquirerClient.Result(false, 80));

        Payment payment = service.process(request("acq-b"));

        assertEquals("DECLINED", payment.status());
        assertEquals(0.0, service.stats().get("successRate"));
    }

    @Test
    void valueDateDefaultsToToday() {
        Payment payment = service.process(request("acq-a"));

        assertEquals(LocalDate.now(), payment.valueDate());
    }

    @Test
    void storedPaymentComesBackUnchanged() {
        Payment saved = service.process(request("acq-a"));

        Payment loaded = service.find(saved.id()).orElseThrow();

        assertEquals(saved, loaded);
    }

    @Test
    @SuppressWarnings("unchecked")
    void statsAreBrokenDownPerAcquirer() {
        when(acquirer.authorize(eq("acq-a"), anyLong())).thenReturn(new AcquirerClient.Result(true, 10));
        when(acquirer.authorize(eq("acq-b"), anyLong())).thenReturn(new AcquirerClient.Result(false, 10));

        service.process(request("acq-a"));
        service.process(request("acq-b"));

        Map<String, Object> byAcquirer = (Map<String, Object>) service.stats().get("byAcquirer");
        assertEquals(Map.of("total", 1L, "declined", 0L), byAcquirer.get("acq-a"));
        assertEquals(Map.of("total", 1L, "declined", 1L), byAcquirer.get("acq-b"));
    }

    @Test
    void sameIdempotencyKeyReturnsTheSamePaymentAndCallsTheAcquirerOnce() {
        Payment first = service.process(request("acq-a"), "order-42");
        Payment second = service.process(request("acq-a"), "order-42");

        assertEquals(first.id(), second.id());
        verify(acquirer, times(1)).authorize(anyString(), anyLong());
        assertEquals(1, repository.count());
        assertEquals(1.0, registry.counter("payments.processed", "outcome", "APPROVED").count());
    }

    @Test
    void differentIdempotencyKeysCreateSeparatePayments() {
        Payment first = service.process(request("acq-a"), "order-1");
        Payment second = service.process(request("acq-a"), "order-2");

        assertTrue(!first.id().equals(second.id()));
        assertEquals(2, repository.count());
    }

    @Test
    void paymentsWithoutAKeyAreNeverTreatedAsDuplicates() {
        service.process(request("acq-a"));
        service.process(request("acq-a"));

        assertEquals(2, repository.count());
    }

    @Test
    void reusingAKeyForADifferentPaymentIsRefused() {
        service.process(request("acq-a"), "order-42");
        PaymentRequest different = new PaymentRequest(9999L, "EUR", "acq-a",
                new Party("Anna Berzina", "LV80BANK0000435195001"),
                new Party("Nordic Travel AS", "NO9386011117947"), "INV-1", null);

        assertThrows(IdempotencyException.class, () -> service.process(different, "order-42"));
        assertEquals(1, repository.count());
    }

    @Test
    void tooLongIdempotencyKeyIsRefused() {
        String tooLong = "k".repeat(256);

        assertThrows(IdempotencyException.class, () -> service.process(request("acq-a"), tooLong));
    }
}
