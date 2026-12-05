package lv.practice.paymentsim;

import java.time.Instant;
import java.time.LocalDate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * The database row for a payment. The API keeps using the {@link Payment} record; this class is
 * only the persistence shape (table "payments", created by Flyway migration V1). Column names follow
 * Spring's default naming: amountCents is column amount_cents, and so on.
 */
@Entity
@Table(name = "payments")
public class PaymentEntity {

    @Id
    private String id;

    @Column(name = "idempotency_key")
    private String idempotencyKey;

    private long amountCents;
    private String currency;
    private String acquirer;
    private String status;
    private long latencyMs;
    private Instant createdAt;
    private String debtorName;
    private String debtorIban;
    private String creditorName;
    private String creditorIban;
    private String reference;
    private LocalDate valueDate;

    /** Required by JPA. */
    protected PaymentEntity() {
    }

    public static PaymentEntity from(Payment payment, String idempotencyKey) {
        PaymentEntity entity = new PaymentEntity();
        entity.id = payment.id();
        entity.idempotencyKey = idempotencyKey;
        entity.amountCents = payment.amountCents();
        entity.currency = payment.currency();
        entity.acquirer = payment.acquirer();
        entity.status = payment.status();
        entity.latencyMs = payment.latencyMs();
        entity.createdAt = payment.createdAt();
        entity.debtorName = payment.debtor().name();
        entity.debtorIban = payment.debtor().iban();
        entity.creditorName = payment.creditor().name();
        entity.creditorIban = payment.creditor().iban();
        entity.reference = payment.reference();
        entity.valueDate = payment.valueDate();
        return entity;
    }

    public Payment toPayment() {
        return new Payment(id, amountCents, currency, acquirer, status, latencyMs, createdAt,
                new Party(debtorName, debtorIban), new Party(creditorName, creditorIban), reference, valueDate);
    }

    public long getAmountCents() {
        return amountCents;
    }

    public String getCurrency() {
        return currency;
    }

    public String getAcquirer() {
        return acquirer;
    }

    public String getCreditorIban() {
        return creditorIban;
    }
}
