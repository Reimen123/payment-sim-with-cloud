package lv.practice.paymentsim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Pure unit tests (no Spring): the acquirer client is a Mockito mock, retry backoff is 0 ms. */
class AcquirerRouterTest {

    private static final List<String> ACQUIRERS = List.of("acq-a", "acq-b", "acq-c");
    private static final AcquirerClient.Result APPROVED = new AcquirerClient.Result(true, 40);
    private static final AcquirerClient.Result DECLINED = new AcquirerClient.Result(false, 40);

    private AcquirerClient client;
    private AcquirerRouter router;

    @BeforeEach
    void setUp() {
        client = mock(AcquirerClient.class);
        router = new AcquirerRouter(client, ACQUIRERS, 2, 0, AcquirerRouter.defaultCircuitConfig());
    }

    private void acquirerReturns(String acquirer, AcquirerClient.Result result) {
        when(client.authorize(eq(acquirer), anyLong())).thenReturn(result);
    }

    private void acquirerIsDown(String acquirer) {
        when(client.authorize(eq(acquirer), anyLong())).thenThrow(new AcquirerUnavailableException(acquirer));
    }

    @Test
    void approvedOnTheFirstTry() {
        acquirerReturns("acq-b", APPROVED);

        AcquirerRouter.Routed routed = router.authorize("acq-b", 1000);

        assertTrue(routed.approved());
        assertEquals("acq-b", routed.acquirerUsed());
        assertEquals(1, routed.attempts());
        assertNull(routed.reason());
    }

    @Test
    void aDeclineIsFinalAndNeverFailsOver() {
        acquirerReturns("acq-b", DECLINED);

        AcquirerRouter.Routed routed = router.authorize("acq-b", 1000);

        assertFalse(routed.approved());
        assertEquals("acq-b", routed.acquirerUsed());
        verify(client, never()).authorize(eq("acq-a"), anyLong());
        verify(client, never()).authorize(eq("acq-c"), anyLong());
    }

    @Test
    void aTechnicalErrorIsRetriedOnTheSameAcquirer() {
        when(client.authorize(eq("acq-b"), anyLong()))
                .thenThrow(new AcquirerUnavailableException("acq-b"))
                .thenReturn(APPROVED);

        AcquirerRouter.Routed routed = router.authorize("acq-b", 1000);

        assertTrue(routed.approved());
        assertEquals("acq-b", routed.acquirerUsed());
        assertEquals(2, routed.attempts());
    }

    @Test
    void failsOverWhenThePreferredAcquirerKeepsFailing() {
        acquirerIsDown("acq-b");
        acquirerReturns("acq-a", APPROVED);

        AcquirerRouter.Routed routed = router.authorize("acq-b", 1000);

        assertTrue(routed.approved());
        assertEquals("acq-a", routed.acquirerUsed());
        assertEquals(3, routed.attempts()); // two on acq-b, one on acq-a
        verify(client, times(2)).authorize(eq("acq-b"), anyLong());
    }

    @Test
    void whenEveryAcquirerIsDownThePaymentIsDeclinedWithAReason() {
        acquirerIsDown("acq-a");
        acquirerIsDown("acq-b");
        acquirerIsDown("acq-c");

        AcquirerRouter.Routed routed = router.authorize("acq-b", 1000);

        assertFalse(routed.approved());
        assertEquals("acq-b", routed.acquirerUsed()); // attributed to the preferred acquirer
        assertEquals("ACQUIRER_UNAVAILABLE", routed.reason());
        assertEquals(6, routed.attempts());
    }

    @Test
    void circuitOpensAfterRepeatedErrorsAndTheBrokenAcquirerIsNotCalledAgain() {
        // Small window so the test is short: open when 4 calls were made and at least half failed.
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(4)
                .minimumNumberOfCalls(4)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofMinutes(5))
                .recordExceptions(AcquirerUnavailableException.class)
                .build();
        router = new AcquirerRouter(client, ACQUIRERS, 1, 0, config);
        acquirerIsDown("acq-b");
        acquirerReturns("acq-a", APPROVED);

        for (int i = 0; i < 4; i++) {
            router.authorize("acq-b", 1000);
        }
        assertEquals(CircuitBreaker.State.OPEN, router.circuitState("acq-b"));

        AcquirerRouter.Routed routed = router.authorize("acq-b", 1000);

        assertTrue(routed.approved());
        assertEquals("acq-a", routed.acquirerUsed());
        verify(client, times(4)).authorize(eq("acq-b"), anyLong()); // still 4: the 5th payment skipped acq-b
        assertEquals("OPEN", router.circuitStates().get("acq-b"));
        assertEquals("CLOSED", router.circuitStates().get("acq-a"));
    }

    @Test
    void anUnknownPreferredAcquirerStillFallsBackToTheKnownOnes() {
        acquirerIsDown("acq-x");
        acquirerReturns("acq-a", APPROVED);

        AcquirerRouter.Routed routed = router.authorize("acq-x", 1000);

        assertTrue(routed.approved());
        assertEquals("acq-a", routed.acquirerUsed());
    }
}
