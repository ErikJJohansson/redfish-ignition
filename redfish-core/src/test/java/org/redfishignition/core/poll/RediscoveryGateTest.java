package org.redfishignition.core.poll;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A firmware update moves several resources at once; a lying stack moves none. */
class RediscoveryGateTest {

    private static final Instant T0 = Instant.parse("2026-12-21T00:00:00Z");

    @Test
    void burstOf404sIsOneDebouncedDiscovery() {
        RediscoveryGate gate = new RediscoveryGate();
        assertEquals(Duration.ofSeconds(2), gate.noteGone(T0).orElseThrow());
        assertTrue(gate.noteGone(T0.plusMillis(10)).isEmpty(), "absorbed");
        assertTrue(gate.noteGone(T0.plusSeconds(1)).isEmpty(), "still one discovery");
        assertTrue(gate.beginAttempt(T0.plusSeconds(2)));
        assertTrue(gate.noteGone(T0.plusSeconds(3)).isEmpty(),
                "404s during the discovery itself are absorbed; the new plan will re-say it");
        gate.attemptFinished();
        assertEquals(1, gate.attempts());
    }

    @Test
    void persistent404GetsAtMostOneDiscoveryPerCooldown() {
        RediscoveryGate gate = new RediscoveryGate();
        gate.noteGone(T0);
        assertTrue(gate.beginAttempt(T0.plusSeconds(2)));
        gate.attemptFinished();
        // Stack still publishes the link, still 404s it, five seconds later.
        Duration delay = gate.noteGone(T0.plusSeconds(7)).orElseThrow();
        assertEquals(Duration.ofSeconds(55), delay,
                "next attempt no sooner than 60 s after the last one started");
        assertTrue(gate.beginAttempt(T0.plusSeconds(62)));
        gate.attemptFinished();
        assertEquals(2, gate.attempts());
    }

    @Test
    void longAfterCooldownTheDebounceRulesAgain() {
        RediscoveryGate gate = new RediscoveryGate();
        gate.noteGone(T0);
        gate.beginAttempt(T0.plusSeconds(2));
        gate.attemptFinished();
        assertEquals(Duration.ofSeconds(2),
                gate.noteGone(T0.plusSeconds(3600)).orElseThrow());
    }

    @Test
    void cancelledOrUnscheduledAttemptsDoNotRun() {
        RediscoveryGate gate = new RediscoveryGate();
        assertFalse(gate.beginAttempt(T0), "nothing scheduled");
        gate.noteGone(T0);
        gate.cancelScheduled();
        assertFalse(gate.beginAttempt(T0.plusSeconds(2)), "device stopping");
        assertEquals(0, gate.attempts());
    }
}
