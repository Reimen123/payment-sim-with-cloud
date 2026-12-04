package lv.practice.paymentsim;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Fake card acquirer / PSP. Adds random latency and can be told to fail a share of
 * requests, either for all acquirers or for one named acquirer, so you have something
 * to alarm on. The API key arrives as an environment variable (on ECS it is injected
 * from AWS Secrets Manager).
 */
@Component
public class AcquirerClient {

    private static final Logger log = LoggerFactory.getLogger(AcquirerClient.class);

    public record Result(boolean approved, long latencyMs) {
    }

    private final Map<String, Double> perAcquirerRates = new ConcurrentHashMap<>();
    private volatile double defaultRate = 0.0;

    public AcquirerClient(@Value("${acquirer.api-key}") String apiKey) {
        // Never log the secret itself - only whether it is there.
        log.atInfo()
                .addKeyValue("apiKeyConfigured", !apiKey.isBlank())
                .log("acquirer client created");
    }

    public Result authorize(String acquirer, long amountCents) {
        long latency = ThreadLocalRandom.current().nextLong(20, 200);
        try {
            Thread.sleep(latency);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        boolean approved = ThreadLocalRandom.current().nextDouble() >= failureRateFor(acquirer);
        return new Result(approved, latency);
    }

    /**
     * With an acquirer name: set the failure rate for that acquirer only.
     * Without one (null or blank): set the rate for all acquirers and clear every per-acquirer setting.
     */
    public void setFailureRate(String acquirer, double rate) {
        double clamped = Math.max(0.0, Math.min(1.0, rate));
        if (acquirer == null || acquirer.isBlank()) {
            defaultRate = clamped;
            perAcquirerRates.clear();
        } else {
            perAcquirerRates.put(acquirer, clamped);
        }
    }

    public double failureRateFor(String acquirer) {
        return perAcquirerRates.getOrDefault(acquirer, defaultRate);
    }

    public Map<String, Object> failureRates() {
        Map<String, Object> rates = new TreeMap<>();
        rates.put("default", defaultRate);
        rates.put("byAcquirer", new TreeMap<>(perAcquirerRates));
        return rates;
    }
}
