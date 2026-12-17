package com.paystream.simulator.acquirer;

import com.paystream.simulator.acquirer.Api.Card;
import com.paystream.simulator.acquirer.Api.Operation;
import com.paystream.simulator.acquirer.Api.OperationResult;
import com.paystream.simulator.acquirer.Api.Status;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

/**
 * The bank's books, in memory, and (since Phase 9c) in its activity files. Every method is {@code
 * synchronized}: decisions are quick, and a lock makes concurrent duplicates of one request id see
 * each other (the second gets the first's result). Delays happen in the controller, outside the
 * lock.
 *
 * <p>Idempotency is by {@code request_id}, the acquirer's idempotency key: a repeated request gets
 * the recorded result and changes nothing. The same id with different content is a conflict.
 *
 * <p>Every recorded operation takes one path: <b>decide → file → apply</b>. The line is written to
 * the activity file (§2.7) before the books change, and {@link #restore} rebuilds the books from
 * the same lines with the same {@link #apply}: what survives a restart is exactly what was filed.
 * Known limit: the files hold no payment tokens, so an authorization restored after a restart
 * behaves like {@code tok_visa} for its capture, void and refunds (token behaviours are test
 * scenarios, not bank state).
 */
public class Ledger {

    /** How the controller must answer. */
    public enum Reply {
        /** 200 after the normal latency. */
        NOW,
        /** 200 after {@code slow-delay}: the caller has usually given up by then. */
        SLOW,
        /** 500 although the operation was recorded. */
        ERROR_AFTER_PROCESSING,
        /** 503, nothing recorded. */
        UNAVAILABLE,
        /** 504 after {@code slow-delay}, nothing recorded. */
        NOT_PROCESSED
    }

    /** {@code result} is null when nothing was recorded (UNAVAILABLE, NOT_PROCESSED). */
    public record Decision(OperationResult result, Reply reply) {}

    /** The same request id was used for a different request. */
    public static class ConflictException extends RuntimeException {
        ConflictException(String requestId) {
            super("request_id " + requestId + " was already used for a different request");
        }
    }

    private static final class Authorization {
        final String token; // null when restored from a file
        final long amount;
        final String currency;
        Long captured;
        boolean voided;
        boolean voidFailedOnce;

        Authorization(String token, long amount, String currency) {
            this.token = token;
            this.amount = amount;
            this.currency = currency;
        }
    }

    /** A successful capture, and how much of it has been given back (Phase 9b). */
    private static final class Capture {
        final String token;
        final long amount;
        final String currency;
        long refunded;

        Capture(String token, long amount, String currency) {
            this.token = token;
            this.amount = amount;
            this.currency = currency;
        }
    }

    /** {@code requestHash}: SHA-256 of the request's content, the conflict check. */
    private record Recorded(String requestHash, OperationResult result) {}

    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ0123456789";

    private final Map<String, Recorded> results = new HashMap<>();
    private final Map<String, Authorization> authorizations = new HashMap<>();
    private final Map<String, Capture> captures = new HashMap<>();
    private final Map<String, Integer> calls = new HashMap<>();
    private final Random random;
    private final ActivityFiles files; // null: memory only (unit tests)
    private final Clock clock;

    public Ledger() {
        this(new SecureRandom());
    }

    Ledger(Random random) {
        this(random, null, Clock.systemUTC());
    }

    public Ledger(Random random, ActivityFiles files, Clock clock) {
        this.random = random;
        this.files = files;
        this.clock = clock;
    }

    public synchronized Decision authorize(Api.AuthorizeRequest r) {
        String hash = hash("authorize|" + r.amount() + "|" + r.currency() + "|" + r.token());
        Optional<Decision> replay = replay(r.requestId(), hash);
        if (replay.isPresent()) {
            return replay.get();
        }
        TokenBehaviour behaviour = TokenBehaviour.of(r.token());
        if (behaviour == TokenBehaviour.TIMEOUT_NOT_PROCESSED) {
            return new Decision(null, Reply.NOT_PROCESSED);
        }
        OperationResult result =
                behaviour.declineCode() != null
                        ? declined(r.requestId(), Operation.AUTHORIZE, behaviour.declineCode())
                        : new OperationResult(
                                r.requestId(),
                                Operation.AUTHORIZE,
                                Status.APPROVED,
                                r.amount(),
                                r.currency(),
                                authorizationCode(),
                                reference(),
                                new Card(
                                        TokenBehaviour.brand(r.token()),
                                        TokenBehaviour.last4(r.token())),
                                null);
        record(result, null, hash, r.token());
        return new Decision(
                result,
                switch (behaviour) {
                    case TIMEOUT_THEN_SUCCESS -> Reply.SLOW;
                    case ERROR_AFTER_PROCESSING -> Reply.ERROR_AFTER_PROCESSING;
                    default -> Reply.NOW;
                });
    }

    public synchronized Decision capture(Api.CaptureRequest r) {
        String hash =
                hash(
                        "capture|"
                                + r.authorizationRequestId()
                                + "|"
                                + r.amount()
                                + "|"
                                + r.currency());
        Optional<Decision> replay = replay(r.requestId(), hash);
        if (replay.isPresent()) {
            return replay.get();
        }
        Authorization auth = authorizations.get(r.authorizationRequestId());
        String decline = null;
        if (auth == null) {
            decline = "authorization_not_found";
        } else if (!auth.currency.equals(r.currency())) {
            decline = "currency_mismatch";
        } else if (auth.voided) {
            decline = "authorization_voided";
        } else if (auth.captured != null) {
            decline = "already_captured"; // one capture per authorization (P7-12)
        } else if (r.amount() > auth.amount) {
            decline = "amount_exceeds_authorization";
        } else if (behaviour(auth.token) == TokenBehaviour.CAPTURE_DECLINED) {
            decline = "authorization_expired";
        }
        OperationResult result =
                decline != null
                        ? declined(r.requestId(), Operation.CAPTURE, decline)
                        : new OperationResult(
                                r.requestId(),
                                Operation.CAPTURE,
                                Status.CAPTURED,
                                r.amount(),
                                r.currency(),
                                null,
                                reference(),
                                null,
                                null);
        record(result, r.authorizationRequestId(), hash, null);
        boolean slow = decline == null && behaviour(auth.token) == TokenBehaviour.CAPTURE_TIMEOUT;
        return new Decision(result, slow ? Reply.SLOW : Reply.NOW);
    }

    public synchronized Decision voidAuthorization(Api.VoidRequest r) {
        String hash = hash("void|" + r.authorizationRequestId());
        Optional<Decision> replay = replay(r.requestId(), hash);
        if (replay.isPresent()) {
            return replay.get();
        }
        Authorization auth = authorizations.get(r.authorizationRequestId());
        if (auth != null
                && behaviour(auth.token) == TokenBehaviour.VOID_UNAVAILABLE_ONCE
                && !auth.voidFailedOnce) {
            auth.voidFailedOnce = true;
            return new Decision(null, Reply.UNAVAILABLE);
        }
        String decline = null;
        if (auth == null) {
            decline = "authorization_not_found";
        } else if (auth.captured != null) {
            decline = "already_captured";
        }
        OperationResult result =
                decline != null
                        ? declined(r.requestId(), Operation.VOID, decline)
                        // voiding twice (another request id) is still VOIDED
                        : new OperationResult(
                                r.requestId(),
                                Operation.VOID,
                                Status.VOIDED,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null);
        record(result, r.authorizationRequestId(), hash, null);
        return new Decision(result, Reply.NOW);
    }

    /**
     * Phase 9b. The bank keeps its own rule, whatever the caller checked: the refunds of a capture
     * never add up to more than it (design §2.5, defence in depth). Several refunds per capture,
     * each with its own request id.
     */
    public synchronized Decision refund(Api.RefundRequest r) {
        String hash =
                hash("refund|" + r.captureRequestId() + "|" + r.amount() + "|" + r.currency());
        Optional<Decision> replay = replay(r.requestId(), hash);
        if (replay.isPresent()) {
            return replay.get();
        }
        Capture capture = captures.get(r.captureRequestId());
        String decline = null;
        if (capture == null) {
            decline = "capture_not_found";
        } else if (!capture.currency.equals(r.currency())) {
            decline = "currency_mismatch";
        } else if (behaviour(capture.token) == TokenBehaviour.REFUND_DECLINED) {
            decline = "refund_not_allowed";
        } else if (capture.refunded + r.amount() > capture.amount) {
            decline = "refund_exceeds_captured";
        }
        OperationResult result =
                decline != null
                        ? declined(r.requestId(), Operation.REFUND, decline)
                        : new OperationResult(
                                r.requestId(),
                                Operation.REFUND,
                                Status.REFUNDED,
                                r.amount(),
                                r.currency(),
                                null,
                                reference(),
                                null,
                                null);
        record(result, r.captureRequestId(), hash, null);
        boolean slow = decline == null && behaviour(capture.token) == TokenBehaviour.REFUND_TIMEOUT;
        return new Decision(result, slow ? Reply.SLOW : Reply.NOW);
    }

    /** What the bank recorded for this request id, if anything (the inquiry). */
    public synchronized Optional<OperationResult> status(String requestId) {
        return Optional.ofNullable(results.get(requestId)).map(Recorded::result);
    }

    /**
     * Every operation call with this request id, recorded or not. Lets tests prove "no re-POST".
     * Not filed: it is a test aid, not bank state.
     */
    public synchronized int calls(String requestId) {
        return calls.getOrDefault(requestId, 0);
    }

    /** Test hook: forget everything, files included. */
    public synchronized void reset() {
        results.clear();
        authorizations.clear();
        captures.clear();
        calls.clear();
        if (files != null) {
            files.deleteAll();
        }
    }

    /**
     * Rebuilds the books from the activity files (startup, §2.7).
     *
     * @return how many operations were restored
     */
    public synchronized int restore() {
        if (files == null) {
            return 0;
        }
        int n = 0;
        for (ActivityFiles.Record line : files.readAll()) {
            apply(line, null);
            n++;
        }
        return n;
    }

    // --- decide → file → apply ----------------------------------------------------------------

    private void record(OperationResult result, String parent, String hash, String token) {
        ActivityFiles.Record line = toRecord(result, parent, hash);
        if (files != null) {
            files.append(line); // throws if it can't be written: then nothing changed
        }
        apply(line, token);
    }

    /** The books' change for one filed operation, live or restored. */
    private void apply(ActivityFiles.Record line, String token) {
        OperationResult result = toResult(line);
        boolean success = result.status() != Status.DECLINED;
        if (success) {
            switch (result.operation()) {
                case AUTHORIZE ->
                        authorizations.put(
                                line.requestId(),
                                new Authorization(token, line.amount(), line.currency()));
                case CAPTURE -> {
                    Authorization auth = authorizations.get(line.parentRequestId());
                    auth.captured = line.amount();
                    captures.put(
                            line.requestId(),
                            new Capture(auth.token, line.amount(), line.currency()));
                }
                case VOID -> authorizations.get(line.parentRequestId()).voided = true;
                case REFUND -> captures.get(line.parentRequestId()).refunded += line.amount();
            }
        }
        results.put(line.requestId(), new Recorded(line.requestHash(), result));
    }

    private ActivityFiles.Record toRecord(OperationResult r, String parent, String hash) {
        return new ActivityFiles.Record(
                r.requestId(),
                r.operation().name().toLowerCase(Locale.ROOT),
                fileStatus(r.status()),
                r.amount(),
                r.currency(),
                r.acquirerReference(),
                clock.instant(),
                r.authorizationCode(),
                r.card() == null ? null : r.card().brand(),
                r.card() == null ? null : r.card().last4(),
                r.declineCode(),
                parent,
                hash);
    }

    private static OperationResult toResult(ActivityFiles.Record line) {
        Operation op = Operation.valueOf(line.operation().toUpperCase(Locale.ROOT));
        Status status =
                switch (line.status()) {
                    case "APPROVED" -> Status.APPROVED;
                    case "DECLINED" -> Status.DECLINED;
                    case "SUCCEEDED" ->
                            switch (op) {
                                case CAPTURE -> Status.CAPTURED;
                                case VOID -> Status.VOIDED;
                                case REFUND -> Status.REFUNDED;
                                case AUTHORIZE ->
                                        throw new IllegalStateException("authorize SUCCEEDED");
                            };
                    default -> throw new IllegalStateException("status " + line.status());
                };
        return new OperationResult(
                line.requestId(),
                op,
                status,
                line.amount(),
                line.currency(),
                line.authorizationCode(),
                line.acquirerReference(),
                line.cardBrand() == null ? null : new Card(line.cardBrand(), line.cardLast4()),
                line.declineCode());
    }

    /**
     * The file's words (§2.7): an authorization is APPROVED or DECLINED; capture, void and refund
     * are SUCCEEDED or DECLINED.
     */
    static String fileStatus(Status status) {
        return switch (status) {
            case APPROVED -> "APPROVED";
            case DECLINED -> "DECLINED";
            case CAPTURED, VOIDED, REFUNDED -> "SUCCEEDED";
        };
    }

    private static OperationResult declined(String requestId, Operation op, String code) {
        return new OperationResult(
                requestId, op, Status.DECLINED, null, null, null, null, null, code);
    }

    private static TokenBehaviour behaviour(String token) {
        return token == null ? TokenBehaviour.APPROVE : TokenBehaviour.of(token);
    }

    private Optional<Decision> replay(String requestId, String hash) {
        calls.merge(requestId, 1, Integer::sum);
        Recorded recorded = results.get(requestId);
        if (recorded == null) {
            return Optional.empty();
        }
        if (!recorded.requestHash().equals(hash)) {
            throw new ConflictException(requestId);
        }
        return Optional.of(new Decision(recorded.result(), Reply.NOW));
    }

    private static String hash(String request) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(request.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String authorizationCode() {
        StringBuilder code = new StringBuilder(6);
        for (int i = 0; i < 6; i++) {
            code.append(CODE_CHARS.charAt(random.nextInt(CODE_CHARS.length())));
        }
        return code.toString();
    }

    private String reference() {
        byte[] bytes = new byte[6];
        random.nextBytes(bytes);
        return "acq_" + HexFormat.of().formatHex(bytes);
    }
}
