package org.redfishignition.simulator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Secrets enter the manual simulator from files, never argv. */
class MainTest {

    @Test
    void secretFileIsOneLineNewlineStripped(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("secret.txt");
        Files.writeString(f, "lab-only-value\n");
        assertEquals("lab-only-value", Main.readSecretFile(f));
    }

    @Test
    void emptyOrMultiLineSecretFileRefused(@TempDir Path dir) throws Exception {
        Path empty = dir.resolve("empty.txt");
        Files.writeString(empty, "\n");
        assertThrows(IllegalArgumentException.class, () -> Main.readSecretFile(empty));
        Path two = dir.resolve("two.txt");
        Files.writeString(two, "user\npassword\n");
        assertThrows(IllegalArgumentException.class, () -> Main.readSecretFile(two));
    }
}
