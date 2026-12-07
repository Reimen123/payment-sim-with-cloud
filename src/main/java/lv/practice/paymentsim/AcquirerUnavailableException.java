package lv.practice.paymentsim;

/**
 * A TECHNICAL failure talking to an acquirer (timeout, connection error, HTTP 5xx). It is different
 * from a decline: a decline is a valid answer ("no"), so it is final and is never retried or failed over.
 * Only this exception is retried, counted by the circuit breaker, and triggers failover.
 */
public class AcquirerUnavailableException extends RuntimeException {

    public AcquirerUnavailableException(String acquirer) {
        super("acquirer unavailable: " + acquirer);
    }
}
