package lv.practice.paymentsim;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Debtor or creditor of a payment. The IBAN check is a format check only (country code,
 * two check digits, 11 to 30 letters/digits); it does not verify the checksum.
 */
public record Party(
        @NotBlank @Size(max = 70) String name,
        @NotBlank @Pattern(regexp = "[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}", message = "must look like an IBAN, e.g. LV80BANK0000435195001") String iban) {
}
