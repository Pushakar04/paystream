package com.paystream.events;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

/**
 * Turns envelopes into bytes and back (decision P5-9).
 *
 * <p>Kafka is configured with byte-array (de)serializers and this class does the JSON, because:
 *
 * <ul>
 *   <li>no {@code __TypeId__} header: the consumer picks the record from {@code event_type} +
 *       {@code event_version}, never from a producer's Java class name;
 *   <li>a malformed message becomes a {@link DecodeResult.Malformed} value here, not an exception
 *       inside the Kafka client's poll loop.
 * </ul>
 *
 * <p>Reading is tolerant where compatibility needs it and strict everywhere else (§2.6): unknown
 * fields are ignored and unknown enum values become {@code UNKNOWN}; but types are not coerced
 * ({@code "125000"} is not a number), duplicate keys are rejected, and every required field must be
 * present. Thread-safe; create one and share it.
 */
public final class EventCodec {

    /** Kafka's default {@code max.message.bytes}. Anything bigger can't have come from Kafka. */
    public static final int MAX_EVENT_BYTES = 1_048_576;

    private final JsonMapper mapper;

    public EventCodec() {
        SimpleModule timestamps = new SimpleModule("paystream-event-timestamps");
        timestamps.addSerializer(Instant.class, new MillisInstantSerializer());
        timestamps.addDeserializer(Instant.class, new MillisInstantDeserializer());
        this.mapper =
                JsonMapper.builder()
                        .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                        .changeDefaultPropertyInclusion(incl ->
                                JsonInclude.Value.construct(
                                        JsonInclude.Include.ALWAYS, JsonInclude.Include.ALWAYS))
                        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                        .enable(EnumFeature.READ_UNKNOWN_ENUM_VALUES_USING_DEFAULT_VALUE)
                        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                        .addModule(timestamps)
                        .build();
    }

    /**
     * @throws IllegalArgumentException if the payload holds an {@code UNKNOWN} enum value. That
     *     value exists only for reading messages from newer producers; writing it is a bug.
     */
    public byte[] encode(EventEnvelope envelope) {
        rejectUnknownValues(envelope.data());
        return mapper.writeValueAsBytes(envelope);
    }

    public DecodeResult decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return new DecodeResult.Malformed("empty message");
        }
        if (bytes.length > MAX_EVENT_BYTES) {
            return new DecodeResult.Malformed("message larger than " + MAX_EVENT_BYTES + " bytes");
        }
        JsonNode tree;
        try {
            tree = mapper.readTree(bytes);
        } catch (JacksonException e) {
            return new DecodeResult.Malformed("not valid JSON: " + e.getOriginalMessage());
        }
        if (tree == null || !tree.isObject()) {
            return new DecodeResult.Malformed("not a JSON object");
        }
        JsonNode type = tree.get("event_type");
        JsonNode version = tree.get("event_version");
        if (type == null
                || !type.isString()
                || version == null
                || !version.canConvertToInt()
                || !version.isIntegralNumber()) {
            return new DecodeResult.Malformed("event_type or event_version missing or invalid");
        }
        var known = EventType.find(type.asString(), version.asInt());
        if (known.isEmpty()) {
            return new DecodeResult.Unknown(type.asString(), version.asInt());
        }
        try {
            Wire wire = mapper.treeToValue(tree, Wire.class);
            if (wire.data() == null || !wire.data().isObject()) {
                return new DecodeResult.Malformed("data must be a JSON object");
            }
            EventPayload data = mapper.treeToValue(wire.data(), known.get().payloadClass());
            return new DecodeResult.Decoded(
                    new EventEnvelope(
                            wire.eventId(),
                            wire.eventType(),
                            wire.eventVersion(),
                            wire.aggregateType(),
                            wire.aggregateId(),
                            wire.aggregateVersion(),
                            wire.merchantId(),
                            wire.livemode(),
                            wire.occurredAt(),
                            wire.producer(),
                            wire.correlationId(),
                            wire.causationId(),
                            data));
        } catch (JacksonException e) {
            return new DecodeResult.Malformed(rootMessage(e));
        } catch (IllegalArgumentException e) {
            return new DecodeResult.Malformed(e.getMessage());
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String message =
                t instanceof JacksonException je ? je.getOriginalMessage() : t.getMessage();
        return message == null ? t.getClass().getSimpleName() : message;
    }

    private static void rejectUnknownValues(EventPayload data) {
        rejectUnknownValues((Record) data, data.eventType() + "."); // every payload is a record
    }

    /** Recurses into nested records ({@code payment_method}, {@code card}, Phase 7). */
    private static void rejectUnknownValues(Record record, String path) {
        for (RecordComponent c : record.getClass().getRecordComponents()) {
            Object value;
            try {
                value = c.getAccessor().invoke(record);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            if (value instanceof Enum<?> e && e.name().equals("UNKNOWN")) {
                throw new IllegalArgumentException(
                        path + c.getName() + " must not be UNKNOWN when writing");
            }
            if (value instanceof Record nested) {
                rejectUnknownValues(nested, path + c.getName() + ".");
            }
        }
    }

    /**
     * The envelope as read, before its payload is typed. Every field must be present; the ones
     * documented as nullable may be {@code null}. Unknown extra fields are ignored.
     */
    private record Wire(
            @JsonProperty(required = true) String eventId,
            @JsonProperty(required = true) String eventType,
            @JsonProperty(required = true) int eventVersion,
            @JsonProperty(required = true) String aggregateType,
            @JsonProperty(required = true) String aggregateId,
            @JsonProperty(required = true) long aggregateVersion,
            @JsonProperty(required = true) String merchantId,
            @JsonProperty(required = true) Boolean livemode,
            @JsonProperty(required = true) Instant occurredAt,
            @JsonProperty(required = true) String producer,
            @JsonProperty(required = true) String correlationId,
            @JsonProperty(required = true) String causationId,
            @JsonProperty(required = true) JsonNode data) {}

    /** Always {@code 2026-12-14T10:15:31.400Z}: UTC, exactly 3 fractional digits. */
    static final DateTimeFormatter MILLIS =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private static final Pattern MILLIS_PATTERN =
            Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z$");

    private static final class MillisInstantSerializer extends ValueSerializer<Instant> {
        @Override
        public void serialize(Instant value, JsonGenerator gen, SerializationContext ctxt) {
            gen.writeString(MILLIS.format(value));
        }
    }

    private static final class MillisInstantDeserializer extends ValueDeserializer<Instant> {
        @Override
        public Instant deserialize(JsonParser p, DeserializationContext ctxt) {
            if (!p.hasToken(tools.jackson.core.JsonToken.VALUE_STRING)) {
                return (Instant) ctxt.handleUnexpectedToken(Instant.class, p);
            }
            String text = p.getString();
            if (!MILLIS_PATTERN.matcher(text).matches()) {
                return (Instant)
                        ctxt.handleWeirdStringValue(
                                Instant.class, text, "expected yyyy-MM-ddTHH:mm:ss.SSSZ (UTC)");
            }
            return Instant.parse(text);
        }
    }
}
