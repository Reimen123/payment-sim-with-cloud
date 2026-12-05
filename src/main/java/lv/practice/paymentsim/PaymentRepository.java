package lv.practice.paymentsim;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

/**
 * Spring Data generates the implementation at startup: findById, save, count and the two derived
 * queries below come for free; only the grouped statistics need a hand-written query.
 */
public interface PaymentRepository extends JpaRepository<PaymentEntity, String> {

    Optional<PaymentEntity> findByIdempotencyKey(String idempotencyKey);

    long countByStatus(String status);

    /** One row per acquirer: how many payments, and how many of them were declined. */
    @Query("""
            select p.acquirer as acquirer,
                   count(p) as total,
                   sum(case when p.status = 'DECLINED' then 1 else 0 end) as declined
            from PaymentEntity p
            group by p.acquirer
            """)
    List<AcquirerStats> statsByAcquirer();

    interface AcquirerStats {
        String getAcquirer();

        Long getTotal();

        Long getDeclined();
    }
}
