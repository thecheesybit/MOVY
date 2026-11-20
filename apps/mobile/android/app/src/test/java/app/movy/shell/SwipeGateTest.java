package app.movy.shell;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SwipeGateTest {
    @Test public void swipesStayOffUntilTheLeaseEnds() {
        assertTrue(SwipeGate.allows(1000, 0));
        assertFalse(SwipeGate.allows(1000, 1000 + SwipeGate.LEASE_MS));
        assertTrue(SwipeGate.allows(1000 + SwipeGate.LEASE_MS, 1000 + SwipeGate.LEASE_MS));
    }
}
