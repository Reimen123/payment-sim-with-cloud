package lv.practice.paymentsim;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Sends an authorization to the customer's preferred acquirer and protects the platform when that
 * acquirer is unhealthy:
 * <ol>
 *   <li><b>Retry</b> on the same acquirer for a technical error (a few attempts, short backoff).</li>
 *   <li><b>Circuit breaker</b> per acquirer: after too many errors it opens and calls to that acquirer are
 *       skipped immediately (no waiting on timeouts, no extra load on a struggling acquirer). After a
 *       cool-down it lets a few probe calls through and closes again if they succeed.</li>
 *   <li><b>Failover</b> to the next acquirer when the preferred one keeps failing or its circuit is open.</li>
 * </ol>
 * A decline is NOT a failure: it is a valid answer, returned as-is without retry or failover.
 *
 * Every attempt writes one log line with the field attemptOutcome (APPROVED, DECLINED, ERROR or
 * CIRCUIT_OPEN). The field is deliberately not called "outcome": CloudWatch metric filters count the
 * "outcome" field once per payment, and a payment can have several attempts.
 */
@Component
public class AcquirerRouter {

    private static final Logger log = LoggerFactory.getLogger(AcquirerRouter.class);

    /**
     * Result of routing one payment. acquirerUsed is the acquirer that answered; if every acquirer
     * failed it is the preferred one, and reason is ACQUIRER_UNAVAILABLE.
     */
    public record Routed(boolean approved, long latencyMs, String acquirerUsed, int attempts, String reason) {
    }

    private final AcquirerClient client;
    private final List<String> acquirers;
    private final int maxAttemptsPerAcquirer;
    private final long retryBackoffMs;
    private final CircuitBreakerRegistry registry;

    @Autowired
    public AcquirerRouter(AcquirerClient client,
                          @Value("${acquirer.routing.acquirers:acq-a,acq-b,acq-c}") List<String> acquirers,
                          @Value("${acquirer.routing.max-attempts-per-acquirer:2}") int maxAttemptsPerAcquirer,
                          @Value("${acquirer.routing.retry-backoff-ms:100}") long retryBackoffMs) {
        this(client, acquirers, maxAttemptsPerAcquirer, retryBackoffMs, defaultCircuitConfig());
    }

    public AcquirerRouter(AcquirerClient client, List<String> acquirers, int maxAttemptsPerAcquirer,
                          long retryBackoffMs, CircuitBreakerConfig circuitConfig) {
        this.client = client;
        this.acquirers = List.copyOf(acquirers);
        this.maxAttemptsPerAcquirer = Math.max(1, maxAttemptsPerAcquirer);
        this.retryBackoffMs = retryBackoffMs;
        this.registry = CircuitBreakerRegistry.of(circuitConfig);
        // One structured log line whenever a breaker changes state (CLOSED -> OPEN -> HALF_OPEN -> CLOSED).
        registry.getEventPublisher().onEntryAdded(added ->
                added.getAddedEntry().getEventPublisher().onStateTransition(event ->
                        log.atWarn()
                                .addKeyValue("acquirer", event.getCircuitBreakerName())
                                .addKeyValue("circuitFrom", event.getStateTransition().getFromState().name())
                                .addKeyValue("circuitTo", event.getStateTransition().getToState().name())
                                .log("circuit breaker state change")));
    }

    /**
     * Opens when at least half of the last 10 calls failed (and at least 5 calls were made). Stays open
     * 20 seconds, then allows 2 probe calls. Only technical errors count as failures, not declines.
     */
    public static CircuitBreakerConfig defaultCircuitConfig() {
        return CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(20))
                .permittedNumberOfCallsInHalfOpenState(2)
                .recordExceptions(AcquirerUnavailableException.class)
                .build();
    }

    public Routed authorize(String preferred, long amountCents) {
        long started = System.nanoTime();
        int attempts = 0;

        for (String name : candidates(preferred)) {
            CircuitBreaker breaker = registry.circuitBreaker(name);
            for (int attempt = 1; attempt <= maxAttemptsPerAcquirer; attempt++) {
                long callStarted = System.nanoTime();
                try {
                    AcquirerClient.Result result = breaker.executeSupplier(() -> client.authorize(name, amountCents));
                    attempts++;
                    logAttempt(name, attempts, result.approved() ? "APPROVED" : "DECLINED", result.latencyMs());
                    return new Routed(result.approved(), result.latencyMs(), name, attempts, null);
                } catch (CallNotPermittedException e) {
                    // Circuit is open: no call was made, go straight to the next acquirer.
                    logAttempt(name, attempts, "CIRCUIT_OPEN", 0);
                    break;
                } catch (AcquirerUnavailableException e) {
                    attempts++;
                    logAttempt(name, attempts, "ERROR", elapsedMs(callStarted));
                    if (attempt < maxAttemptsPerAcquirer) {
                        pause(retryBackoffMs * attempt);
                    }
                }
            }
        }
        return new Routed(false, elapsedMs(started), preferred, attempts, "ACQUIRER_UNAVAILABLE");
    }

    /** The preferred acquirer first, then the other known acquirers in their configured order. */
    private List<String> candidates(String preferred) {
        Set<String> order = new LinkedHashSet<>();
        order.add(preferred);
        order.addAll(acquirers);
        return new ArrayList<>(order);
    }

    public CircuitBreaker.State circuitState(String acquirer) {
        return registry.circuitBreaker(acquirer).getState();
    }

    public Map<String, String> circuitStates() {
        Map<String, String> states = new TreeMap<>();
        for (String name : acquirers) {
            states.put(name, circuitState(name).name());
        }
        return states;
    }

    public Map<String, Object> failureRates() {
        return client.failureRates();
    }

    private void logAttempt(String acquirer, int attempt, String attemptOutcome, long latencyMs) {
        boolean problem = "ERROR".equals(attemptOutcome) || "CIRCUIT_OPEN".equals(attemptOutcome);
        (problem ? log.atWarn() : log.atInfo())
                .addKeyValue("acquirer", acquirer)
                .addKeyValue("attempt", attempt)
                .addKeyValue("attemptOutcome", attemptOutcome)
                .addKeyValue("latencyMs", latencyMs)
                .log("acquirer attempt");
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static void pause(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
