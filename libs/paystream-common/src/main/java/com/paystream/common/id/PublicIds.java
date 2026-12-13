package com.paystream.common.id;

import java.util.Objects;
import java.util.UUID;

/**
 * Converts internal UUIDs to and from public, prefixed identifiers such as {@code
 * pay_01JF3Z8Q4M2K7V9T1B6X5N0C3R}.
 *
 * <h2>Encoding</h2>
 *
 * The 128-bit UUID is written as 26 characters of Crockford Base32 (the encoding used by ULIDs):
 *
 * <ul>
 *   <li>26 × 5 bits = 130 bits, so the first character only carries the top 3 bits and is always
 *       {@code 0..7};
 *   <li>the alphabet excludes I, L, O, U to avoid transcription mistakes;
 *   <li>the alphabet is in ascending ASCII order, so encoded strings sort exactly like the
 *       underlying UUIDv7 values: public IDs stay time-ordered.
 * </ul>
 *
 * <p>Decoding is case-insensitive but strict otherwise: wrong prefix, wrong length or an illegal
 * character throws {@link InvalidPublicIdException}. Never "best effort" an identifier.
 */
public final class PublicIds {

    private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final int ENCODED_LENGTH = 26;
    private static final byte[] DECODE = new byte[128];

    static {
        java.util.Arrays.fill(DECODE, (byte) -1);
        for (int i = 0; i < ALPHABET.length; i++) {
            DECODE[ALPHABET[i]] = (byte) i;
            DECODE[Character.toLowerCase(ALPHABET[i])] = (byte) i;
        }
    }

    private PublicIds() {}

    /** Generates a new UUIDv7 and returns its public form. */
    public static String newId(IdPrefix prefix) {
        return encode(prefix, UuidV7.next());
    }

    public static String encode(IdPrefix prefix, UUID uuid) {
        Objects.requireNonNull(prefix, "prefix");
        Objects.requireNonNull(uuid, "uuid");
        return prefix.value() + "_" + encodeBase32(uuid);
    }

    /**
     * Parses a public ID and checks it has the expected type.
     *
     * @throws InvalidPublicIdException if the ID is malformed or has a different prefix
     */
    public static UUID decode(IdPrefix expected, String publicId) {
        Objects.requireNonNull(expected, "expected");
        if (publicId == null) {
            throw new InvalidPublicIdException("ID is missing");
        }
        String requiredPrefix = expected.value() + "_";
        if (!publicId.startsWith(requiredPrefix)) {
            throw new InvalidPublicIdException(
                    "Expected an ID starting with '" + requiredPrefix + "'");
        }
        return decodeBase32(publicId.substring(requiredPrefix.length()));
    }

    static String encodeBase32(UUID uuid) {
        long msb = uuid.getMostSignificantBits();
        long lsb = uuid.getLeastSignificantBits();
        char[] out = new char[ENCODED_LENGTH];
        // Walk the 128-bit number 5 bits at a time, from the least significant end.
        for (int i = 0; i < ENCODED_LENGTH; i++) {
            int shift = 5 * i;
            long bits;
            if (shift < 64) {
                bits = lsb >>> shift;
                if (shift > 59) { // the 5-bit group straddles the lsb/msb boundary
                    bits |= msb << (64 - shift);
                }
            } else {
                bits = msb >>> (shift - 64);
            }
            out[ENCODED_LENGTH - 1 - i] = ALPHABET[(int) (bits & 0x1F)];
        }
        return new String(out);
    }

    static UUID decodeBase32(String encoded) {
        if (encoded.length() != ENCODED_LENGTH) {
            throw new InvalidPublicIdException("ID has an invalid length");
        }
        long msb = 0;
        long lsb = 0;
        for (int i = 0; i < ENCODED_LENGTH; i++) {
            char c = encoded.charAt(i);
            int value = c < 128 ? DECODE[c] : -1;
            if (value < 0) {
                throw new InvalidPublicIdException("ID contains an invalid character");
            }
            if (i == 0 && value > 7) { // would overflow 128 bits
                throw new InvalidPublicIdException("ID is out of range");
            }
            // 128-bit left shift by 5, then OR in the new 5 bits.
            msb = (msb << 5) | (lsb >>> 59);
            lsb = (lsb << 5) | value;
        }
        return new UUID(msb, lsb);
    }
}
