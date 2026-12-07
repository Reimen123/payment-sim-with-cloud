package lv.practice.paymentsim;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255;

    private final AcquirerRouter acquirerRouter;
    private final PaymentRepository repository;
    private final Counter approvedCounter;
    private final Counter declinedCounter;
    private final MeterRegistry registry;

    public PaymentService(AcquirerRouter acquirerRouter, PaymentRepository repository, MeterRegistry registry) {
        this.acquirerRouter = acquirerRouter;
        this.repository = repository;
        this.registry = registry;
        this.approvedCounter = Counter.builder("payments.processed").tag("outcome", "APPROVED").register(registry);
        this.declinedCounter = Counter.builder("payments.processed").tag("outcome", "DECLINED").register(registry);
    }

    public Payment process(PaymentRequest request) {
        return process(request, null);
    }

    /**
     * Idempotency: if the caller sends the same Idempotency-Key again (a retry after a timeout, say),
     * it gets the original result back and the acquirer is NOT called a second time, so the customer
     * is not charged twice. The database enforces this with a unique constraint on idempotency_key,
     * which also protects against two identical requests arriving at the same moment.
     */
    public Payment process(PaymentRequest request, String idempotencyKey) {
        String key = normalise(idempotencyKey);

        if (key != null) {
            Optional<PaymentEntity> existing = repository.findByIdempotencyKey(key);
            if (existing.isPresent()) {
                return replay(existing.get(), request, key);
            }
        }

        // The slow call to the acquirer (with retry, circuit breaker and failover) happens outside any
        // database transaction. The payment is stored under the acquirer that actually answered.
        long started = System.nanoTime();
        AcquirerRouter.Routed routed = acquirerRouter.authorize(request.acquirer(), request.amountCents());
        long totalNanos = System.nanoTime() - started;      // the time the customer really waited
        boolean approved = routed.approved();
        String status = approved ? "APPROVED" : "DECLINED";
        registry.timer("payment.authorize", "acquirer", routed.acquirerUsed(), "status", status)
                .record(totalNanos, java.util.concurrent.TimeUnit.NANOSECONDS);

        LocalDate valueDate = request.valueDate() != null ? request.valueDate() : LocalDate.now();

        Payment payment = new Payment(UUID.randomUUID().toString(), request.amountCents(), request.currency(),
                routed.acquirerUsed(), status, routed.latencyMs(), Instant.now().truncatedTo(ChronoUnit.MICROS),
                request.debtor(), request.creditor(), request.reference(), valueDate);

        try {
            repository.saveAndFlush(PaymentEntity.from(payment, key));
        } catch (DataIntegrityViolationException e) {
            if (key == null) {
                throw e;
            }
            // Another request with the same key was saved between our check and our insert: it wins.
            // (Both requests did call the acquirer here; see README "Idempotency" for the stricter
            // reserve-first pattern that avoids that.)
            PaymentEntity winner = repository.findByIdempotencyKey(key).orElseThrow(() -> e);
            return replay(winner, request, key);
        }

        if (approved) {
            approvedCounter.increment();
        } else {
            declinedCounter.increment();
        }
        logOutcome(payment, approved, request.acquirer(), routed);
        return payment;
    }

    private static String normalise(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        String key = idempotencyKey.trim();
        if (key.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new IdempotencyException("Idempotency-Key is longer than " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        return key;
    }

    /**
     * Same key + same request = return the stored payment. Same key + different request is a client
     * bug, so it is refused instead of silently returning an unrelated payment.
     *
     * The log line deliberately has no "outcome" field: the CloudWatch metric filter counts every
     * line with outcome=APPROVED or DECLINED, and a replay is not a new payment.
     */
    private Payment replay(PaymentEntity stored, PaymentRequest request, String key) {
        boolean sameRequest = stored.getAmountCents() == request.amountCents()
                && stored.getCurrency().equals(request.currency())
                && stored.getCreditorIban().equals(request.creditor().iban());
        if (!sameRequest) {
            throw new IdempotencyException("Idempotency-Key was already used for a different payment");
        }
        Payment payment = stored.toPayment();
        log.atInfo()
                .addKeyValue("paymentId", payment.id())
                .addKeyValue("acquirer", payment.acquirer())
                .log("idempotent replay, acquirer not called");
        return payment;
    }

    /**
     * One JSON log line per payment. Full IBANs and names are personal data, so they are not
     * logged; the creditor's country (first two letters of the IBAN) is enough to analyse in CloudWatch.
     */
    private void logOutcome(Payment payment, boolean approved, String preferredAcquirer, AcquirerRouter.Routed routed) {
        LoggingEventBuilder builder = approved ? log.atInfo() : log.atWarn();
        builder.addKeyValue("paymentId", payment.id())
                .addKeyValue("outcome", payment.status())
                .addKeyValue("acquirer", payment.acquirer())
                .addKeyValue("latencyMs", payment.latencyMs())
                .addKeyValue("currency", payment.currency())
                .addKeyValue("amountCents", payment.amountCents())
                .addKeyValue("creditorCountry", payment.creditor().iban().substring(0, 2))
                .addKeyValue("attempts", routed.attempts());
        if (!payment.acquirer().equals(preferredAcquirer)) {
            builder = builder.addKeyValue("failedOverFrom", preferredAcquirer);
        }
        if (routed.reason() != null) {
            builder = builder.addKeyValue("reason", routed.reason());
        }
        builder.log(approved ? "payment processed" : "payment declined");
    }

    public Optional<Payment> find(String id) {
        return repository.findById(id).map(PaymentEntity::toPayment);
    }

    public Map<String, Object> stats() {
        long approved = repository.countByStatus("APPROVED");
        long declined = repository.countByStatus("DECLINED");
        long total = approved + declined;
        double successRate = total == 0 ? 1.0 : (double) approved / total;

        Map<String, Object> byAcquirer = new TreeMap<>();
        for (PaymentRepository.AcquirerStats row : repository.statsByAcquirer()) {
            byAcquirer.put(row.getAcquirer(), Map.of("total", row.getTotal(), "declined", row.getDeclined()));
        }

        return Map.of(
                "total", total,
                "approved", approved,
                "declined", declined,
                "successRate", successRate,
                "byAcquirer", byAcquirer,
                "injectedFailureRates", acquirerRouter.failureRates(),
                "circuitBreakers", acquirerRouter.circuitStates());
    }
}
