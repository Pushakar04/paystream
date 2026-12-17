package com.paystream.events;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The released contract files (schemas and golden samples), read from the classpath.
 *
 * <p>{@code paystream-events/schemas.lock} lists every released file with its SHA-256, so it
 * doubles as the index: this works the same from this module's tests and from a consumer service
 * that has the jar on its test classpath and wants to prove it can read every sample.
 *
 * <p>Layout (§2.4, §2.6):
 *
 * <pre>
 * schemas/&lt;event_type&gt;/v&lt;version&gt;/r&lt;revision&gt;.json          one file per released revision
 * samples/&lt;event_type&gt;/v&lt;version&gt;/r&lt;revision&gt;/&lt;scenario&gt;.json
 * </pre>
 *
 * A revision is a compatible change inside one version (only optional fields added). The highest
 * revision is the current one; older ones stay forever so the compatibility tests can check new
 * code against them.
 *
 * <p>Phase 10 adds the <b>public</b> webhook contract under {@code public/} (phase-10 §2.3): the
 * bodies merchants receive, a different shape from the internal events. Same layout and the same
 * lock:
 *
 * <pre>
 * public/schemas/&lt;public_type&gt;/v&lt;version&gt;/r&lt;revision&gt;.json
 * public/samples/&lt;public_type&gt;/v&lt;version&gt;/r&lt;revision&gt;/&lt;scenario&gt;.json
 * </pre>
 *
 * Each public sample has the scenario name of the internal sample it was derived from, so a
 * consumer can check its mapper against both.
 */
public final class ContractFiles {

    public static final String ROOT = "paystream-events/";
    public static final String LOCK = "schemas.lock";

    private static final Pattern LOCK_LINE = Pattern.compile("^([0-9a-f]{64})  (\\S+)$");
    private static final Pattern SCHEMA =
            Pattern.compile("^schemas/([a-z_.]+)/v(\\d+)/r(\\d+)\\.json$");
    private static final Pattern SAMPLE =
            Pattern.compile("^samples/([a-z_.]+)/v(\\d+)/r(\\d+)/([a-z0-9-]+)\\.json$");

    private static final Pattern PUBLIC_SCHEMA =
            Pattern.compile("^public/schemas/([a-z_.]+)/v(\\d+)/r(\\d+)\\.json$");
    private static final Pattern PUBLIC_SAMPLE =
            Pattern.compile("^public/samples/([a-z_.]+)/v(\\d+)/r(\\d+)/([a-z0-9-]+)\\.json$");

    private ContractFiles() {}

    /** One line of the lock file. */
    public record LockEntry(String sha256, String path) {}

    /** A released schema revision. {@code name} is an event type, or {@code envelope}. */
    public record SchemaFile(String path, String name, int version, int revision) {
        public byte[] bytes() {
            return read(path);
        }
    }

    /** A frozen example message: a complete envelope as it would travel. */
    public record Sample(
            String path, String eventType, int version, int revision, String scenario) {
        public byte[] bytes() {
            return read(path);
        }
    }

    public static List<LockEntry> lock() {
        List<LockEntry> entries = new ArrayList<>();
        String text = new String(read(LOCK), StandardCharsets.UTF_8);
        for (String line : text.split("\\R")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            Matcher m = LOCK_LINE.matcher(line);
            if (!m.matches()) {
                throw new IllegalStateException("bad line in " + LOCK + ": " + line);
            }
            entries.add(new LockEntry(m.group(1), m.group(2)));
        }
        return entries;
    }

    public static List<SchemaFile> schemas() {
        return schemas(SCHEMA);
    }

    /** The public webhook schemas (Phase 10); {@code name} is the public event type. */
    public static List<SchemaFile> publicSchemas() {
        return schemas(PUBLIC_SCHEMA);
    }

    private static List<SchemaFile> schemas(Pattern pattern) {
        List<SchemaFile> out = new ArrayList<>();
        for (LockEntry e : lock()) {
            Matcher m = pattern.matcher(e.path());
            if (m.matches()) {
                out.add(
                        new SchemaFile(
                                e.path(),
                                m.group(1),
                                Integer.parseInt(m.group(2)),
                                Integer.parseInt(m.group(3))));
            }
        }
        return out;
    }

    public static List<Sample> samples() {
        return samples(SAMPLE);
    }

    /** The public webhook samples (Phase 10): complete bodies as a merchant receives them. */
    public static List<Sample> publicSamples() {
        return samples(PUBLIC_SAMPLE);
    }

    private static List<Sample> samples(Pattern pattern) {
        List<Sample> out = new ArrayList<>();
        for (LockEntry e : lock()) {
            Matcher m = pattern.matcher(e.path());
            if (m.matches()) {
                out.add(
                        new Sample(
                                e.path(),
                                m.group(1),
                                Integer.parseInt(m.group(2)),
                                Integer.parseInt(m.group(3)),
                                m.group(4)));
            }
        }
        return out;
    }

    /** True for paths that follow the layout above (the lock test rejects anything else). */
    public static boolean isContractPath(String path) {
        return SCHEMA.matcher(path).matches()
                || SAMPLE.matcher(path).matches()
                || PUBLIC_SCHEMA.matcher(path).matches()
                || PUBLIC_SAMPLE.matcher(path).matches();
    }

    public static byte[] read(String path) {
        try (InputStream in =
                ContractFiles.class.getClassLoader().getResourceAsStream(ROOT + path)) {
            if (in == null) {
                throw new IllegalStateException(
                        "contract file not on the classpath: " + ROOT + path);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
