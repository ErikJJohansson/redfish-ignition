package org.redfishignition.core.transport;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Service credentials. The password arrives through a supplier so the
 * embedding application (gateway secret handling, in the module phase)
 * owns storage; core never logs it and {@link #toString()} never shows it.
 */
public record Credentials(String username, Supplier<String> passwordSupplier) {

    public Credentials {
        Objects.requireNonNull(username, "username");
        Objects.requireNonNull(passwordSupplier, "passwordSupplier");
    }

    public static Credentials of(String username, String password) {
        Objects.requireNonNull(password, "password");
        return new Credentials(username, () -> password);
    }

    String password() {
        String value = passwordSupplier.get();
        return value == null ? "" : value;
    }

    @Override
    public String toString() {
        return "Credentials[username=" + username + ", secret redacted]";
    }
}
