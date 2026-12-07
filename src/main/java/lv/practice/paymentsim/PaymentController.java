package lv.practice.paymentsim;

import java.util.Map;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PaymentController {

    private final PaymentService paymentService;
    private final AcquirerClient acquirerClient;

    public PaymentController(PaymentService paymentService, AcquirerClient acquirerClient) {
        this.paymentService = paymentService;
        this.acquirerClient = acquirerClient;
    }

    /**
     * Validation errors never reach this method: see ApiExceptionHandler.
     * Optional header Idempotency-Key: repeating a request with the same key returns the original
     * payment instead of creating (and charging) a second one.
     */
    @PostMapping("/payments")
    public Payment create(@Valid @RequestBody PaymentRequest request,
                          @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        return paymentService.process(request, idempotencyKey);
    }

    @GetMapping("/payments/{id}")
    public ResponseEntity<?> get(@PathVariable String id) {
        return paymentService.find(id)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(404).body(Map.of("error", "not found")));
    }

    @GetMapping("/payments/stats")
    public Map<String, Object> stats() {
        return paymentService.stats();
    }

    /**
     * Practice helper: make the fake acquirer misbehave for a share of requests (rate 0.0 - 1.0).
     * type=decline (default): the acquirer answers "declined". type=error: the acquirer is down, so the
     * router retries, trips its circuit breaker and fails over to another acquirer.
     * With ?acquirer=acq-b only that acquirer is affected; without it all acquirers are set
     * and any per-acquirer setting is cleared (so rate=0 alone resets everything of that type).
     */
    @PostMapping("/chaos/failure-rate")
    public Map<String, Object> setFailureRate(@RequestParam double rate,
                                              @RequestParam(required = false) String acquirer,
                                              @RequestParam(defaultValue = "decline") String type) {
        if ("error".equalsIgnoreCase(type)) {
            acquirerClient.setErrorRate(acquirer, rate);
        } else {
            acquirerClient.setFailureRate(acquirer, rate);
        }
        return acquirerClient.failureRates();
    }
}
