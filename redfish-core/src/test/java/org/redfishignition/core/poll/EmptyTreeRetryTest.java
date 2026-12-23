package org.redfishignition.core.poll;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The live gate's one-way tree: empty must keep asking, politely, forever. */
class EmptyTreeRetryTest {

    @Test
    void backoffDoublesToTheCapAndNeverGivesUp() {
        EmptyTreeRetry retry = new EmptyTreeRetry(Duration.ofSeconds(30),
                Duration.ofMinutes(15), () -> 0);
        assertEquals(Duration.ofSeconds(30), retry.noteEmptyOrFailed());
        assertEquals(Duration.ofSeconds(60), retry.noteEmptyOrFailed());
        assertEquals(Duration.ofSeconds(120), retry.noteEmptyOrFailed());
        assertEquals(Duration.ofSeconds(240), retry.noteEmptyOrFailed());
        assertEquals(Duration.ofSeconds(480), retry.noteEmptyOrFailed());
        assertEquals(Duration.ofMinutes(15), retry.noteEmptyOrFailed(), "capped");
        assertEquals(Duration.ofMinutes(15), retry.noteEmptyOrFailed(),
                "still asking a weekend later, once per cap interval");
    }

    @Test
    void fastConfiguredRetryIsFlooredAndPopulatedResets() {
        EmptyTreeRetry retry = new EmptyTreeRetry(Duration.ofSeconds(1),
                Duration.ofMinutes(15), () -> 0);
        assertEquals(Duration.ofSeconds(30), retry.noteEmptyOrFailed(),
                "discovery is dozens of GETs; 1 s is a hammer");
        retry.attemptStarted();
        retry.notePopulated();
        assertEquals(0, retry.consecutive());
        assertEquals(1, retry.attempts());
        assertEquals(Duration.ofSeconds(30), retry.noteEmptyOrFailed());
    }

    @Test
    void jitterOnlyEverAddsAndCapBelowBaseRefuses() {
        EmptyTreeRetry retry = new EmptyTreeRetry(Duration.ofSeconds(30),
                Duration.ofMinutes(15), () -> 1.0);
        assertTrue(retry.noteEmptyOrFailed().compareTo(Duration.ofSeconds(30)) > 0);
        assertThrows(IllegalArgumentException.class,
                () -> new EmptyTreeRetry(Duration.ofHours(1), Duration.ofMinutes(15), () -> 0));
    }
}
