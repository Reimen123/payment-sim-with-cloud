package lv.practice.paymentsim;

import java.time.Instant;
import java.time.LocalDate;

public record Payment(
        String id,
        long amountCents,
        String currency,
        String acquirer,
        String status,
        long latencyMs,
        Instant createdAt,
        Party debtor,
        Party creditor,
        String reference,
        LocalDate valueDate) {
}
