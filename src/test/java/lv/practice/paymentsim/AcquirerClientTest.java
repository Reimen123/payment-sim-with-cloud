package lv.practice.paymentsim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AcquirerClientTest {

    @Test
    void failureRateCanBeSetForOneAcquirer() {
        AcquirerClient client = new AcquirerClient("test-key");

        client.setFailureRate("acq-b", 1.0);

        assertFalse(client.authorize("acq-b", 100).approved());
        assertTrue(client.authorize("acq-a", 100).approved());
        assertEquals(1.0, client.failureRateFor("acq-b"));
        assertEquals(0.0, client.failureRateFor("acq-a"));
    }

    @Test
    void rateWithoutAcquirerAppliesToAllAndClearsOverrides() {
        AcquirerClient client = new AcquirerClient("test-key");
        client.setFailureRate("acq-b", 1.0);

        client.setFailureRate(null, 0.0);
        assertTrue(client.authorize("acq-b", 100).approved());

        client.setFailureRate(null, 1.0);
        assertFalse(client.authorize("acq-a", 100).approved());
    }

    @Test
    void rateIsClampedToZeroAndOne() {
        AcquirerClient client = new AcquirerClient("test-key");

        client.setFailureRate("acq-a", 5.0);
        assertEquals(1.0, client.failureRateFor("acq-a"));

        client.setFailureRate("acq-a", -2.0);
        assertEquals(0.0, client.failureRateFor("acq-a"));
    }

    @Test
    void errorRateMakesOneAcquirerThrowAndLeavesOthersAlone() {
        AcquirerClient client = new AcquirerClient("test-key");

        client.setErrorRate("acq-b", 1.0);

        assertThrows(AcquirerUnavailableException.class, () -> client.authorize("acq-b", 100));
        assertTrue(client.authorize("acq-a", 100).approved());

        client.setErrorRate(null, 0.0);
        assertTrue(client.authorize("acq-b", 100).approved());
    }
}
