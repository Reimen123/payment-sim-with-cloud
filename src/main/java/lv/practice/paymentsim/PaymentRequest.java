package lv.practice.paymentsim;

import java.time.LocalDate;

import jakarta.validation.Valid;
import jakarta.validation.constraints.FutureOrPresent;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * The JSON body of POST /payments. The record is the "schema": Jackson maps JSON field names
 * to the components below, and Bean Validation enforces the annotated rules.
 * reference and valueDate are optional (valueDate defaults to today).
 */
public record PaymentRequest(
        @NotNull @Positive Long amountCents,
        @NotBlank @Pattern(regexp = "[A-Z]{3}", message = "must be a 3-letter uppercase currency code") String currency,
        @NotBlank @Size(max = 32) String acquirer,
        @NotNull @Valid Party debtor,
        @NotNull @Valid Party creditor,
        @Size(max = 140) String reference,
        @FutureOrPresent LocalDate valueDate) {
}
