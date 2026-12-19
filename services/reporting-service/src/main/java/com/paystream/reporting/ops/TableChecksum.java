package com.paystream.reporting.ops;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.reporting.infrastructure.Binary;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Compares projection tables (phase-12 §2.10, §14.1 #5): a checksum of a whole table, and the rows
 * that differ between two tables of the same shape.
 *
 * <p>The columns come from {@code information_schema}, in table order, so a column added by a later
 * migration is compared without touching this class. Every value takes part; the read models have
 * no wall-clock column, so equal events give equal tables.
 */
public final class TableChecksum {

    /** Rows and SHA-256 (hex) of a table, rows in primary-key order. */
    public record Summary(String table, long rows, String sha256) {}

    /**
     * One row that is not the same in both tables.
     *
     * @param kind {@code different}, {@code missing_from_rebuild} or {@code only_in_rebuild}
     * @param columns for {@code different}: the columns whose values differ
     */
    public record Difference(
            String table, String kind, Map<String, String> key, List<String> columns) {}

    private static final char COLUMN = '\u001f';
    private static final char ROW = '\u001e';
    private static final String NULL = "\u0000";

    private TableChecksum() {}

    public static List<String> columns(JdbcTemplate jdbc, String table) {
        return jdbc.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()"
                        + " AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION",
                String.class,
                table);
    }

    public static List<String> primaryKey(JdbcTemplate jdbc, String table) {
        return jdbc.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?"
                        + " AND CONSTRAINT_NAME = 'PRIMARY' ORDER BY ORDINAL_POSITION",
                String.class,
                table);
    }

    /**
     * Reads the whole table in primary-key order. The digest covers the column names too, so two
     * tables of different shape never match.
     */
    public static Summary of(JdbcTemplate jdbc, String table) {
        List<String> columns = columns(jdbc, table);
        if (columns.isEmpty()) {
            throw new IllegalStateException("No such table: " + table);
        }
        MessageDigest digest = sha256();
        digest.update(String.join(",", columns).getBytes(StandardCharsets.UTF_8));
        long[] rows = {0};
        StringBuilder line = new StringBuilder();
        jdbc.query(
                "SELECT "
                        + String.join(", ", columns)
                        + " FROM "
                        + table
                        + " ORDER BY "
                        + String.join(", ", primaryKey(jdbc, table)),
                rs -> {
                    line.setLength(0);
                    line.append(ROW);
                    for (int i = 1; i <= columns.size(); i++) {
                        if (i > 1) {
                            line.append(COLUMN);
                        }
                        line.append(text(rs.getObject(i)));
                    }
                    digest.update(line.toString().getBytes(StandardCharsets.UTF_8));
                    rows[0]++;
                });
        return new Summary(table, rows[0], HexFormat.of().formatHex(digest.digest()));
    }

    /**
     * Rows of {@code live} and {@code rebuilt} that differ, at most {@code limit} of each kind.
     * NULL-safe: {@code NULL <=> NULL} is true, so an empty column equals an empty column.
     */
    public static List<Difference> differences(
            JdbcTemplate jdbc, String live, String rebuilt, int limit) {
        List<String> columns = columns(jdbc, live);
        List<String> key = primaryKey(jdbc, live);
        String join = join(key, "l", "r");
        String keyColumns = String.join(", ", key.stream().map(k -> "l." + k).toList());
        String same =
                String.join(" AND ", columns.stream().map(c -> "l." + c + " <=> r." + c).toList());
        List<Difference> found = new ArrayList<>();
        // In live: missing from the rebuild, or different.
        jdbc.query(
                "SELECT "
                        + keyColumns
                        + ", r."
                        + key.getFirst()
                        + " IS NULL AS missing FROM "
                        + live
                        + " l LEFT JOIN "
                        + rebuilt
                        + " r ON "
                        + join
                        + " WHERE NOT ("
                        + same
                        + ") ORDER BY "
                        + keyColumns
                        + " LIMIT "
                        + limit,
                rs -> {
                    Map<String, Object> raw = new LinkedHashMap<>();
                    for (String k : key) {
                        raw.put(k, rs.getObject(k));
                    }
                    boolean missing = rs.getBoolean("missing");
                    found.add(
                            new Difference(
                                    live,
                                    missing ? "missing_from_rebuild" : "different",
                                    render(raw),
                                    missing
                                            ? List.of()
                                            : differingColumns(jdbc, live, rebuilt, columns, raw)));
                });
        // Only in the rebuild.
        String rebuiltKey = String.join(", ", key.stream().map(k -> "r." + k).toList());
        jdbc.query(
                "SELECT "
                        + rebuiltKey
                        + " FROM "
                        + rebuilt
                        + " r LEFT JOIN "
                        + live
                        + " l ON "
                        + join
                        + " WHERE l."
                        + key.getFirst()
                        + " IS NULL ORDER BY "
                        + rebuiltKey
                        + " LIMIT "
                        + limit,
                rs -> {
                    Map<String, Object> raw = new LinkedHashMap<>();
                    for (String k : key) {
                        raw.put(k, rs.getObject(k));
                    }
                    found.add(new Difference(live, "only_in_rebuild", render(raw), List.of()));
                });
        return found;
    }

    private static List<String> differingColumns(
            JdbcTemplate jdbc,
            String live,
            String rebuilt,
            List<String> columns,
            Map<String, Object> key) {
        String where = String.join(" AND ", key.keySet().stream().map(k -> k + " = ?").toList());
        Object[] args = key.values().toArray();
        Map<String, Object> a = jdbc.queryForMap("SELECT * FROM " + live + " WHERE " + where, args);
        Map<String, Object> b =
                jdbc.queryForMap("SELECT * FROM " + rebuilt + " WHERE " + where, args);
        return columns.stream()
                .filter(c -> !Objects.equals(text(a.get(c)), text(b.get(c))))
                .toList();
    }

    private static String join(List<String> key, String a, String b) {
        return String.join(
                " AND ", key.stream().map(k -> a + "." + k + " = " + b + "." + k).toList());
    }

    /** Payment and merchant ids as the API shows them; other values as text. */
    private static Map<String, String> render(Map<String, Object> raw) {
        Map<String, String> key = new LinkedHashMap<>();
        raw.forEach((column, value) -> {
            if (value instanceof byte[] b && b.length == 16 && column.equals("payment_id")) {
                key.put(column, PublicIds.encode(IdPrefix.PAYMENT, Binary.uuid(b)));
            } else if (value instanceof byte[] b
                    && b.length == 16
                    && column.equals("merchant_id")) {
                key.put(column, PublicIds.encode(IdPrefix.MERCHANT, Binary.uuid(b)));
            } else {
                key.put(column, text(value));
            }
        });
        return key;
    }

    static String text(Object value) {
        if (value == null) {
            return NULL;
        }
        if (value instanceof byte[] b) {
            return HexFormat.of().formatHex(b);
        }
        return value.toString();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
