package com.paystream.events;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Released contract files never change (§2.6). A consumer deployed last week, or a replay of a
 * 7-day-old topic, depends on exactly these bytes.
 */
class SchemaLockTest {

    private static final String HOW_TO =
            "\nReleased contract files are immutable. To change a contract, add a new revision"
                    + " (optional fields only) or a new version, then add its line to"
                    + " schemas.lock. See the comment at the top of schemas.lock.";

    @Test
    void everyLockedFileIsUnchanged() {
        List<String> changed = new ArrayList<>();
        for (ContractFiles.LockEntry e : ContractFiles.lock()) {
            String actual = sha256(ContractFiles.read(e.path()));
            if (!actual.equals(e.sha256())) {
                changed.add(e.path() + " (expected " + e.sha256() + ", is " + actual + ")");
            }
        }
        assertThat(changed).as("released files that changed" + HOW_TO).isEmpty();
    }

    @Test
    void everyContractFileIsLockedAndFollowsTheLayout() throws Exception {
        Set<String> locked =
                ContractFiles.lock().stream()
                        .map(ContractFiles.LockEntry::path)
                        .collect(Collectors.toSet());
        List<String> present = filesOnDisk();

        List<String> unlocked = new ArrayList<>();
        for (String path : present) {
            if (!locked.contains(path)) {
                unlocked.add(sha256(ContractFiles.read(path)) + "  " + path);
            }
        }
        assertThat(unlocked)
                .as("contract files missing from schemas.lock; add these lines once reviewed")
                .isEmpty();
        assertThat(present).allSatisfy(p -> assertThat(ContractFiles.isContractPath(p)).isTrue());
        assertThat(locked).allSatisfy(p -> assertThat(present).contains(p));
    }

    @Test
    void lineEndingsDoNotChangeTheHash() {
        byte[] lf = "{\n  \"a\": 1\n}\n".getBytes();
        byte[] crlf = "{\r\n  \"a\": 1\r\n}\r\n".getBytes();
        assertThat(sha256(crlf)).isEqualTo(sha256(lf));
    }

    /**
     * SHA-256 with CRLF normalised to LF, so a Windows checkout with {@code core.autocrlf} (which
     * .gitattributes should already prevent) can't fail the build.
     */
    static String sha256(byte[] bytes) {
        String text =
                new String(bytes, java.nio.charset.StandardCharsets.UTF_8).replace("\r\n", "\n");
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            text.getBytes(
                                                    java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> filesOnDisk() throws IOException, URISyntaxException {
        Path root =
                Path.of(
                                SchemaLockTest.class
                                        .getClassLoader()
                                        .getResource(ContractFiles.ROOT + ContractFiles.LOCK)
                                        .toURI())
                        .getParent();
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(Files::isRegularFile)
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .filter(p -> !p.equals(ContractFiles.LOCK))
                    .sorted()
                    .toList();
        }
    }
}
