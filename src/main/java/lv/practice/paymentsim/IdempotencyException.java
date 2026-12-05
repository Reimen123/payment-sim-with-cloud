package lv.practice.paymentsim;

/** The Idempotency-Key header was used wrongly (too long, or reused for a different request). */
public class IdempotencyException extends RuntimeException {

    public IdempotencyException(String message) {
        super(message);
    }
}
