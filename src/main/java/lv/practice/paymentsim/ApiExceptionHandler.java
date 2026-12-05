package lv.practice.paymentsim;

import java.util.Map;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Turns invalid requests into a 400 with a readable body and one structured log line
 * (outcome=REJECTED), so rejected requests can be counted in CloudWatch Logs Insights.
 * They do not count as DECLINED, so the declined-payments alarm is not affected.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex) {
        Map<String, String> fields = new TreeMap<>();
        ex.getBindingResult().getFieldErrors()
                .forEach(error -> fields.putIfAbsent(error.getField(), error.getDefaultMessage()));

        log.atWarn()
                .addKeyValue("outcome", "REJECTED")
                .addKeyValue("invalidFields", String.join(",", fields.keySet()))
                .log("request validation failed");

        return ResponseEntity.badRequest().body(Map.of("error", "validation failed", "fields", fields));
    }

    /** Idempotency-Key misuse: 422 Unprocessable Entity, logged as REJECTED (not DECLINED). */
    @ExceptionHandler(IdempotencyException.class)
    public ResponseEntity<Map<String, Object>> handleIdempotency(IdempotencyException ex) {
        log.atWarn()
                .addKeyValue("outcome", "REJECTED")
                .addKeyValue("invalidFields", "Idempotency-Key")
                .log("idempotency key rejected");

        return ResponseEntity.unprocessableEntity().body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadable(HttpMessageNotReadableException ex) {
        log.atWarn()
                .addKeyValue("outcome", "REJECTED")
                .addKeyValue("invalidFields", "body")
                .log("request body missing or not valid JSON");

        return ResponseEntity.badRequest().body(Map.of("error", "request body is missing or not valid JSON"));
    }
}
