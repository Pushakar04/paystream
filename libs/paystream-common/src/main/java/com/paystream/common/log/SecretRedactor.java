package com.paystream.common.log;

import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes secrets and personal data from text that is about to be logged (phase-13 §2.4, P13-5).
 *
 * <p>This is a <b>safety net</b>, not the control: code must not log secrets in the first place,
 * and the canary ITs fail if it does, masked or not. The net is for what review can't see: a
 * library's exception message quoting a header, a {@code toString()} that grows a field, a SQL
 * error echoing a value.
 *
 * <p>Each rule keeps what helps debugging and drops the secret: an API key keeps its public prefix
 * ({@code ps_test_01HX…_[redacted]}), an email its first character and domain. Public ids ({@code
 * pay_…}, {@code mer_…}), request ids and amounts are never touched. Masking is idempotent:
 * redacting a redacted string changes nothing.
 */
public final class SecretRedactor {

    /** What a masked secret is replaced with. */
    public static final String MASK = "[redacted]";

    private record Rule(String hint, Pattern pattern, Function<Matcher, String> replacement) {}

    private static final List<Rule> RULES =
            List.of(
                    // API key: ps_<mode>_<12 Crockford prefix>_<secret+checksum>. The prefix is
                    // public (it's what support asks for); everything after it is masked. Loose on
                    // the secret part so a truncated or mangled key is still caught.
                    new Rule(
                            "ps_",
                            Pattern.compile(
                                    "\\b(ps_(?:test|live)_[0-9A-HJKMNP-TV-Z]{12}_)[A-Za-z0-9_-]{8,}"),
                            m -> m.group(1) + MASK),
                    // Operator token: pso_<name>_<43 base64url>.
                    new Rule(
                            "pso_",
                            Pattern.compile("\\b(pso_[a-z][a-z0-9-]{1,31}_)[A-Za-z0-9_-]{8,}"),
                            m -> m.group(1) + MASK),
                    // Refresh token rt_<43> and webhook signing secret whsec_<43>.
                    new Rule(
                            "rt_",
                            Pattern.compile("\\b(rt_)[A-Za-z0-9_-]{16,}"),
                            m -> m.group(1) + MASK),
                    new Rule(
                            "whsec_",
                            Pattern.compile("\\b(whsec_)[A-Za-z0-9_+/=-]{8,}"),
                            m -> m.group(1) + MASK),
                    // A JWT (passport, access token): header.payload[.signature], header base64url
                    // of '{"' = "eyJ".
                    new Rule(
                            "eyJ",
                            Pattern.compile(
                                    "\\beyJ[A-Za-z0-9_-]*\\.[A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]*)?"),
                            m -> "eyJ" + MASK),
                    // Credentials in an Authorization-style header, whatever their shape. Bearer
                    // needs 8+ token characters and Basic a base64-looking value (a digit, + / or
                    // =), so prose like "basic validation failed" is left alone. A value an earlier
                    // rule
                    // already masked (Bearer pso_alice_[redacted]) is kept as it is.
                    new Rule(
                            "",
                            Pattern.compile(
                                    "(?i)\\b(bearer)(\\s+)[A-Za-z0-9._~+/=-]{8,}+(?!\\[redacted])"),
                            m -> m.group(1) + m.group(2) + MASK),
                    new Rule(
                            "",
                            Pattern.compile(
                                    "(?i)\\b(basic)(\\s+)(?=[A-Za-z0-9+/]*[0-9+/=])[A-Za-z0-9+/]{8,}+={0,2}+(?!\\[redacted])"),
                            m -> m.group(1) + m.group(2) + MASK),
                    // Shapeless secrets next to their name: password=…, "secret":"…", X-Api-Key: …
                    // (an unset "null" and Kafka's own "[hidden]" are left alone: masking them is
                    // noise)
                    new Rule(
                            "",
                            Pattern.compile(
                                    "(?i)(\"?\\b(?:password|passwd|new_password|current_password|secret|client_secret|api[-_]?key|x-api-key)\"?\\s*[:=]\\s*\"?)(?!null\\b|\\[hidden\\])([^\"\\s,&}]+)"),
                            m -> m.group(1) + MASK),
                    // Email: first character and domain kept, enough to tell two merchants apart.
                    new Rule(
                            "@",
                            Pattern.compile(
                                    "\\b([A-Za-z0-9._%+-])[A-Za-z0-9._%+-]*@([A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.[A-Za-z]{2,})\\b"),
                            m -> m.group(1) + MASK + "@" + m.group(2)),
                    // A card-number-shaped digit run that passes Luhn. No PAN exists anywhere
                    // (tokens only); this is defence in depth. Only IINs 2-6, so the 13-digit epoch
                    // milliseconds in logs (which start with 1) are never touched.
                    new Rule(
                            "",
                            Pattern.compile("(?<![\\d-])[2-6](?:[ -]?\\d){12,18}(?![\\d-])"),
                            SecretRedactor::maskCard));

    private SecretRedactor() {}

    /**
     * The text with every secret masked; {@code null} and secret-free text come back as they are.
     */
    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = text;
        for (Rule rule : RULES) {
            if (!rule.hint().isEmpty() && !out.contains(rule.hint())) {
                continue;
            }
            Matcher m = rule.pattern().matcher(out);
            if (!m.find()) {
                continue;
            }
            StringBuilder sb = new StringBuilder(out.length());
            do {
                m.appendReplacement(sb, Matcher.quoteReplacement(rule.replacement().apply(m)));
            } while (m.find());
            m.appendTail(sb);
            out = sb.toString();
        }
        return out;
    }

    private static String maskCard(Matcher m) {
        String found = m.group();
        String digits = found.replaceAll("[ -]", "");
        if (digits.length() < 13 || digits.length() > 19 || !luhn(digits)) {
            return found;
        }
        return MASK + digits.substring(digits.length() - 4);
    }

    static boolean luhn(String digits) {
        int sum = 0;
        boolean twice = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (twice) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            twice = !twice;
        }
        return sum % 10 == 0;
    }
}
