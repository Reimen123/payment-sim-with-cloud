package lv.practice.paymentsim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The same service against a REAL MySQL 8.4 started in Docker by Testcontainers (Aurora MySQL is
 * MySQL-compatible). It proves that the Flyway migration runs on MySQL and that the unique
 * constraint really stops duplicates when several requests with the same key arrive together.
 * Skipped automatically if Docker is not running.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
class PaymentMysqlTest {

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4");

    @Autowired
    private PaymentRepository repository;

    private PaymentService service;

    private static PaymentRequest request() {
        return new PaymentRequest(1000L, "EUR", "acq-a",
                new Party("Anna Berzina", "LV80BANK0000435195001"),
                new Party("Nordic Travel AS", "NO9386011117947"),
                "INV-1", null);
    }

    private static AcquirerRouter router(AcquirerClient client) {
        return new AcquirerRouter(client, List.of("acq-a", "acq-b", "acq-c"), 2, 0,
                AcquirerRouter.defaultCircuitConfig());
    }

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        AcquirerClient acquirer = mock(AcquirerClient.class);
        when(acquirer.authorize(anyString(), anyLong())).thenReturn(new AcquirerClient.Result(true, 50));
        service = new PaymentService(router(acquirer), repository, new SimpleMeterRegistry());
    }

    @Test
    void migrationRunsAndPaymentRoundTripsOnMySql() {
        Payment saved = service.process(request());

        assertEquals(saved, service.find(saved.id()).orElseThrow());
    }

    @Test
    void identicalRequestsAtTheSameTimeCreateExactlyOnePayment() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Payment>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> service.process(request(), "order-race"));
            }
            List<Future<Payment>> futures = pool.invokeAll(tasks);

            Set<String> ids = futures.stream().map(f -> {
                try {
                    return f.get().id();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).collect(Collectors.toSet());

            assertEquals(1, ids.size(), "every caller must get the same payment back");
            assertEquals(1, repository.count(), "only one row may exist");
        } finally {
            pool.shutdownNow();
        }
    }
}
