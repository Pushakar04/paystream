package com.paystream.merchant.security;

import com.paystream.merchant.domain.ApiKey;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import java.util.zip.CRC32;

/**
 * The API key wire format: {@code ps_<mode>_<prefix>_<secret><checksum>}, always 70 characters.
 *
 * <pre>
 * ps_test_4K7QZ2M9XWAB_Zx8fN...43 chars...Q1w9Kp
 * |  |    |            |                  |
 * |  |    |            |                  checksum: 6 Crockford Base32 chars (30 bits of CRC32)
 * |  |    |            secret: 32 random bytes, base64url, no padding (43 chars, 256 bits)
 * |  |    prefix: 12 random Crockford Base32 chars (60 bits): the public lookup id
 * |  mode: test | live
 * product marker, so secret scanners can recognise a leaked key
 * </pre>
 *
 * <p>Parsing is <b>positional</b>, not {@code split("_")}: base64url secrets can themselves contain
 * {@code _}.
 *
 * <p>The checksum is not a security feature (CRC32 is trivially forgeable). It lets the gateway
 * reject typos and random garbage without a cache or database lookup, which makes floods of made-up
 * keys cheap to turn away.
 */
public final class ApiKeyFormat {

    static final String CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    static final int PREFIX_LENGTH = 12;
    static final int SECRET_BYTES = 32;
    static final int SECRET_LENGTH = 43;
    static final int CHECKSUM_LENGTH = 6;
    public static final int KEY_LENGTH = 3 + 4 + 1 + PREFIX_LENGTH + 1 + SECRET_LENGTH + 6;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DECODER = Base64.getUrlDecoder();

    private ApiKeyFormat() {}

    /** A parsed key. {@code secret} is the 43-char base64url text that gets HMAC-ed. */
    public record ParsedKey(ApiKey.Mode mode, String prefix, String secret) {
        @Override
        public String toString() { // never print the secret, even by accident in a log line
            return "ParsedKey[" + displayPrefix(mode, prefix) + "]";
        }
    }

    /** A freshly generated key: the full plaintext (shown once) and its parts. */
    public record GeneratedKey(String plaintext, ParsedKey parts) {
        @Override
        public String toString() {
            return "GeneratedKey[" + parts + "]";
        }
    }

    public static GeneratedKey generate(ApiKey.Mode mode) {
        char[] prefix = new char[PREFIX_LENGTH];
        for (int i = 0; i < PREFIX_LENGTH; i++) {
            prefix[i] = CROCKFORD.charAt(RANDOM.nextInt(32));
        }
        byte[] secretBytes = new byte[SECRET_BYTES];
        RANDOM.nextBytes(secretBytes);
        String body =
                "ps_"
                        + mode.lower()
                        + "_"
                        + new String(prefix)
                        + "_"
                        + B64.encodeToString(secretBytes);
        String plaintext = body + checksum(body);
        return new GeneratedKey(
                plaintext,
                new ParsedKey(
                        mode, new String(prefix), body.substring(body.length() - SECRET_LENGTH)));
    }

    /**
     * Strict parse. Returns empty for anything malformed, including a wrong checksum, so callers
     * can't tell (and attackers can't learn) which part was wrong.
     */
    public static Optional<ParsedKey> parse(String key) {
        if (key == null || key.length() != KEY_LENGTH || !key.startsWith("ps_")) {
            return Optional.empty();
        }
        ApiKey.Mode mode;
        if (key.startsWith("ps_test_")) {
            mode = ApiKey.Mode.TEST;
        } else if (key.startsWith("ps_live_")) {
            mode = ApiKey.Mode.LIVE;
        } else {
            return Optional.empty();
        }
        String prefix = key.substring(8, 8 + PREFIX_LENGTH);
        if (key.charAt(20) != '_' || !isCrockford(prefix)) {
            return Optional.empty();
        }
        String secret = key.substring(21, 21 + SECRET_LENGTH);
        String body = key.substring(0, KEY_LENGTH - CHECKSUM_LENGTH);
        String checksum = key.substring(KEY_LENGTH - CHECKSUM_LENGTH);
        if (!isCanonicalSecret(secret) || !checksum(body).equals(checksum)) {
            return Optional.empty();
        }
        return Optional.of(new ParsedKey(mode, prefix, secret));
    }

    /** The non-secret part merchants see in listings, e.g. {@code ps_test_4K7QZ2M9XWAB}. */
    public static String displayPrefix(ApiKey.Mode mode, String prefix) {
        return "ps_" + mode.lower() + "_" + prefix;
    }

    static String checksum(String body) {
        CRC32 crc = new CRC32();
        crc.update(body.getBytes(StandardCharsets.US_ASCII));
        long value = crc.getValue() & ((1L << 30) - 1); // low 30 bits = 6 x 5-bit chars
        char[] out = new char[CHECKSUM_LENGTH];
        for (int i = CHECKSUM_LENGTH - 1; i >= 0; i--) {
            out[i] = CROCKFORD.charAt((int) (value & 31));
            value >>>= 5;
        }
        return new String(out);
    }

    private static boolean isCrockford(String s) {
        return s.chars().allMatch(c -> CROCKFORD.indexOf(c) >= 0);
    }

    /**
     * 43 base64url chars carry 258 bits, 2 more than the 32 bytes. Requiring the canonical encoding
     * (decode, re-encode, compare) means each secret has exactly one valid spelling.
     */
    private static boolean isCanonicalSecret(String secret) {
        try {
            byte[] bytes = B64_DECODER.decode(secret);
            boolean canonical =
                    bytes.length == SECRET_BYTES && B64.encodeToString(bytes).equals(secret);
            Arrays.fill(bytes, (byte) 0);
            return canonical;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
