package org.redfishignition.core.testutil;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Loads committed fixture trees ({@code <root>/redfish/v1/.../index.json},
 * one file per URI) into URI-to-JSON maps the stub server can serve and
 * tests can mutate in memory. The committed tree is never edited.
 */
public final class Fixtures {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Fixtures() {
    }

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public static Map<String, JsonNode> syntheticCdu() {
        return loadTree(find("fixtures/cdu-synthetic")
                .orElseThrow(() -> new IllegalStateException("synthetic fixture not found from "
                        + System.getProperty("user.dir"))));
    }

    /** DMTF mockup fetched by scripts/fetch_dmtf_mockup.py, when present. Never committed. */
    public static Optional<Path> dmtfMockupDir() {
        String property = System.getProperty("redfish.dmtfMockup");
        if (property != null && Files.isDirectory(Path.of(property))) {
            return Optional.of(Path.of(property));
        }
        return find("build/dmtf-public-cooling-unit");
    }

    /** DMTF public-pdu mockup, same rule: fetched, never committed. */
    public static Optional<Path> dmtfPduMockupDir() {
        String property = System.getProperty("redfish.dmtfPduMockup");
        if (property != null && Files.isDirectory(Path.of(property))) {
            return Optional.of(Path.of(property));
        }
        return find("build/dmtf-public-pdu");
    }

    private static Optional<Path> find(String relative) {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve(relative);
            if (Files.isDirectory(candidate)) {
                return Optional.of(candidate);
            }
            dir = dir.getParent();
        }
        return Optional.empty();
    }

    public static Map<String, JsonNode> loadTree(Path root) {
        Map<String, JsonNode> tree = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(p -> p.getFileName().toString().equals("index.json")).sorted().forEach(p -> {
                Path resourceDir = root.relativize(p.getParent());
                String uri = "/" + resourceDir.toString().replace('\\', '/');
                try {
                    tree.put(uri, MAPPER.readTree(p.toFile()));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return tree;
    }
}
