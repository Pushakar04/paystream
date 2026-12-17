package com.paystream.simulator.acquirer;

import com.paystream.simulator.acquirer.Api.Card;
import com.paystream.simulator.acquirer.Api.Operation;
import com.paystream.simulator.acquirer.Api.OperationResult;
import com.paystream.simulator.acquirer.Api.Status;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

/**
 * The bank's books, in memory. Every method is {@code synchronized}: decisions are quick and
 * in-memory, and a lock makes concurrent duplicates of one request id see each other (the second
 * gets the first's result). Delays happen in the controller, outside the lock.
 *
 * <p>Idempotency is by {@code request_id}, the acquirer's idempotency key: a repeated request gets
 * the recorded result and changes nothing. The same id with different content is a conflict.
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
        final String token;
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

    private record Recorded(String fingerprint, OperationResult result) {}

    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ0123456789";

    private final Map<String, Recorded> results = new HashMap<>();
    private final Map<String, Authorization> authorizations = new HashMap<>();
    private final Map<String, Capture> captures = new HashMap<>();
    private final Map<String, Integer> calls = new HashMap<>();
    private final Random random;

    public Ledger() {
        this(new SecureRandom());
    }

    Ledger(Random random) {
        this.random = random;
    }

    public synchronized Decision authorize(Api.AuthorizeRequest r) {
        String fingerprint = "authorize|" + r.amount() + "|" + r.currency() + "|" + r.token();
        Optional<Decision> replay = replay(r.requestId(), fingerprint);
        if (replay.isPresent()) {
            return replay.get();
        }
        TokenBehaviour behaviour = TokenBehaviour.of(r.token());
        if (behaviour == TokenBehaviour.TIMEOUT_NOT_PROCESSED) {
            return new Decision(null, Reply.NOT_PROCESSED);
        }
        OperationResult result;
        if (behaviour.declineCode() != null) {
            result =
                    new OperationResult(
                            r.requestId(),
                            Operation.AUTHORIZE,
                            Status.DECLINED,
                            null,
                            null,
                            null,
                            null,
                            null,
                            behaviour.declineCode());
        } else {
            authorizations.put(
                    r.requestId(), new Authorization(r.token(), r.amount(), r.currency()));
            result =
                    new OperationResult(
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
        }
        results.put(r.requestId(), new Recorded(fingerprint, result));
        return new Decision(
                result,
                switch (behaviour) {
                    case TIMEOUT_THEN_SUCCESS -> Reply.SLOW;
                    case ERROR_AFTER_PROCESSING -> Reply.ERROR_AFTER_PROCESSING;
                    default -> Reply.NOW;
                });
    }

    public synchronized Decision capture(Api.CaptureRequest r) {
        String fingerprint =
                "capture|" + r.authorizationRequestId() + "|" + r.amount() + "|" + r.currency();
        Optional<Decision> replay = replay(r.requestId(), fingerprint);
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
        } else if (TokenBehaviour.of(auth.token) == TokenBehaviour.CAPTURE_DECLINED) {
            decline = "authorization_expired";
        }
        OperationResult result;
        if (decline != null) {
            result =
                    new OperationResult(
                            r.requestId(),
                            Operation.CAPTURE,
                            Status.DECLINED,
                            null,
                            null,
                            null,
                            null,
                            null,
                            decline);
        } else {
            auth.captured = r.amount();
            captures.put(r.requestId(), new Capture(auth.token, r.amount(), r.currency()));
            result =
                    new OperationResult(
                            r.requestId(),
                            Operation.CAPTURE,
                            Status.CAPTURED,
                            r.amount(),
                            r.currency(),
                            null,
                            reference(),
                            null,
                            null);
        }
        results.put(r.requestId(), new Recorded(fingerprint, result));
        boolean slow =
                decline == null && TokenBehaviour.of(auth.token) == TokenBehaviour.CAPTURE_TIMEOUT;
        return new Decision(result, slow ? Reply.SLOW : Reply.NOW);
    }

    public synchronized Decision voidAuthorization(Api.VoidRequest r) {
        String fingerprint = "void|" + r.authorizationRequestId();
        Optional<Decision> replay = replay(r.requestId(), fingerprint);
        if (replay.isPresent()) {
            return replay.get();
        }
        Authorization auth = authorizations.get(r.authorizationRequestId());
        if (auth != null
                && TokenBehaviour.of(auth.token) == TokenBehaviour.VOID_UNAVAILABLE_ONCE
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
        OperationResult result;
        if (decline != null) {
            result =
                    new OperationResult(
                            r.requestId(),
                            Operation.VOID,
                            Status.DECLINED,
                            null,
                            null,
                            null,
                            null,
                            null,
                            decline);
        } else {
            auth.voided = true; // voiding twice (another request id) is still VOIDED
            result =
                    new OperationResult(
                            r.requestId(),
                            Operation.VOID,
                            Status.VOIDED,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null);
        }
        results.put(r.requestId(), new Recorded(fingerprint, result));
        return new Decision(result, Reply.NOW);
    }

    /**
     * Phase 9b. The bank keeps its own rule, whatever the caller checked: the refunds of a capture
     * never add up to more than it (design §2.5, defence in depth). Several refunds per capture,
     * each with its own request id.
     */
    public synchronized Decision refund(Api.RefundRequest r) {
        String fingerprint =
                "refund|" + r.captureRequestId() + "|" + r.amount() + "|" + r.currency();
        Optional<Decision> replay = replay(r.requestId(), fingerprint);
        if (replay.isPresent()) {
            return replay.get();
        }
        Capture capture = captures.get(r.captureRequestId());
        String decline = null;
        if (capture == null) {
            decline = "capture_not_found";
        } else if (!capture.currency.equals(r.currency())) {
            decline = "currency_mismatch";
        } else if (TokenBehaviour.of(capture.token) == TokenBehaviour.REFUND_DECLINED) {
            decline = "refund_not_allowed";
        } else if (capture.refunded + r.amount() > capture.amount) {
            decline = "refund_exceeds_captured";
        }
        OperationResult result;
        if (decline != null) {
            result =
                    new OperationResult(
                            r.requestId(),
                            Operation.REFUND,
                            Status.DECLINED,
                            null,
                            null,
                            null,
                            null,
                            null,
                            decline);
        } else {
            capture.refunded += r.amount();
            result =
                    new OperationResult(
                            r.requestId(),
                            Operation.REFUND,
                            Status.REFUNDED,
                            r.amount(),
                            r.currency(),
                            null,
                            reference(),
                            null,
                            null);
        }
        results.put(r.requestId(), new Recorded(fingerprint, result));
        boolean slow =
                decline == null
                        && TokenBehaviour.of(capture.token) == TokenBehaviour.REFUND_TIMEOUT;
        return new Decision(result, slow ? Reply.SLOW : Reply.NOW);
    }

    /** What the bank recorded for this request id, if anything (the inquiry). */
    public synchronized Optional<OperationResult> status(String requestId) {
        return Optional.ofNullable(results.get(requestId)).map(Recorded::result);
    }

    /**
     * Every operation call with this request id, recorded or not. Lets tests prove "no re-POST".
     */
    public synchronized int calls(String requestId) {
        return calls.getOrDefault(requestId, 0);
    }

    public synchronized void reset() {
        results.clear();
        authorizations.clear();
        captures.clear();
        calls.clear();
    }

    private Optional<Decision> replay(String requestId, String fingerprint) {
        calls.merge(requestId, 1, Integer::sum);
        Recorded recorded = results.get(requestId);
        if (recorded == null) {
            return Optional.empty();
        }
        if (!recorded.fingerprint().equals(fingerprint)) {
            throw new ConflictException(requestId);
        }
        return Optional.of(new Decision(recorded.result(), Reply.NOW));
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
