package lv.practice.paymentsim;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);
    private static final int MAX_STORED = 10_000;

    private final Map<String, Payment> store = new ConcurrentHashMap<>();
    private final AcquirerClient acquirerClient;
    private final Counter approvedCounter;
    private final Counter declinedCounter;

    public PaymentService(AcquirerClient acquirerClient, MeterRegistry registry) {
        this.acquirerClient = acquirerClient;
        this.approvedCounter = Counter.builder("payments.processed").tag("outcome", "APPROVED").register(registry);
        this.declinedCounter = Counter.builder("payments.processed").tag("outcome", "DECLINED").register(registry);
    }

    public Payment process(PaymentRequest request) {
        AcquirerClient.Result result = acquirerClient.authorize(request.acquirer(), request.amountCents());
        boolean approved = result.approved();
        String status = approved ? "APPROVED" : "DECLINED";
        LocalDate valueDate = request.valueDate() != null ? request.valueDate() : LocalDate.now();

        Payment payment = new Payment(UUID.randomUUID().toString(), request.amountCents(), request.currency(),
                request.acquirer(), status, result.latencyMs(), Instant.now(),
                request.debtor(), request.creditor(), request.reference(), valueDate);
        if (store.size() >= MAX_STORED) {
            store.clear(); // keep the toy app's memory bounded
        }
        store.put(payment.id(), payment);

        if (approved) {
            approvedCounter.increment();
        } else {
            declinedCounter.increment();
        }
        logOutcome(payment, approved);
        return payment;
    }

    /**
     * One JSON log line per payment. Full IBANs and names are personal data, so they are not
     * logged; the creditor's country (first two letters of the IBAN) is enough to analyse in CloudWatch.
     */
    private void logOutcome(Payment payment, boolean approved) {
        LoggingEventBuilder builder = approved ? log.atInfo() : log.atWarn();
        builder.addKeyValue("paymentId", payment.id())
                .addKeyValue("outcome", payment.status())
                .addKeyValue("acquirer", payment.acquirer())
                .addKeyValue("latencyMs", payment.latencyMs())
                .addKeyValue("currency", payment.currency())
                .addKeyValue("amountCents", payment.amountCents())
                .addKeyValue("creditorCountry", payment.creditor().iban().substring(0, 2))
                .log(approved ? "payment processed" : "payment declined");
    }

    public Optional<Payment> find(String id) {
        return Optional.ofNullable(store.get(id));
    }

    public Map<String, Object> stats() {
        long total = store.size();
        long approved = store.values().stream().filter(p -> "APPROVED".equals(p.status())).count();
        double successRate = total == 0 ? 1.0 : (double) approved / total;

        Map<String, List<Payment>> grouped = store.values().stream()
                .collect(Collectors.groupingBy(Payment::acquirer));
        Map<String, Object> byAcquirer = new TreeMap<>();
        grouped.forEach((name, payments) -> {
            long declined = payments.stream().filter(p -> "DECLINED".equals(p.status())).count();
            byAcquirer.put(name, Map.of("total", (long) payments.size(), "declined", declined));
        });

        return Map.of(
                "total", total,
                "approved", approved,
                "declined", total - approved,
                "successRate", successRate,
                "byAcquirer", byAcquirer,
                "injectedFailureRates", acquirerClient.failureRates());
    }
}
