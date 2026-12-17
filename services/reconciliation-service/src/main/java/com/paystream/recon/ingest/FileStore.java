package com.paystream.recon.ingest;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.recon.infrastructure.Binary;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** {@code recon_files} and {@code file_records}. */
@Repository
public class FileStore {

    /** An ingested file, as much as ingest needs to compare a re-delivery. */
    public record Ingested(LocalDate businessDate, String sha256) {}

    private final JdbcTemplate jdbc;

    public FileStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Ingested> byDate(LocalDate date) {
        return jdbc
                .query(
                        "SELECT business_date, sha256 FROM recon_files WHERE business_date = ?",
                        (rs, n) -> new Ingested(rs.getObject(1, LocalDate.class), rs.getString(2)),
                        date)
                .stream()
                .findFirst();
    }

    /** The first and the newest ingested business date, if any file was ingested. */
    public Optional<LocalDate[]> range() {
        return Optional.ofNullable(
                jdbc.queryForObject(
                        "SELECT MIN(business_date), MAX(business_date) FROM recon_files",
                        (rs, n) ->
                                rs.getObject(1) == null
                                        ? null
                                        : new LocalDate[] {
                                            rs.getObject(1, LocalDate.class),
                                            rs.getObject(2, LocalDate.class)
                                        }));
    }

    /** The file and all its records, or nothing (a duplicate date or request id fails it whole). */
    @Transactional
    public void ingest(ActivityFile file, String fileName, Instant now) {
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(
                c -> {
                    PreparedStatement ps =
                            c.prepareStatement(
                                    "INSERT INTO recon_files (business_date, file_name, sha256,"
                                            + " record_count, amount_sum, ingested_at)"
                                            + " VALUES (?, ?, ?, ?, ?, ?)",
                                    Statement.RETURN_GENERATED_KEYS);
                    ps.setObject(1, file.businessDate());
                    ps.setString(2, fileName);
                    ps.setString(3, file.sha256());
                    ps.setInt(4, file.records().size());
                    ps.setLong(5, file.amountSum());
                    ps.setTimestamp(6, Timestamp.from(now));
                    return ps;
                },
                key);
        long fileId = key.getKey().longValue();
        List<FileRecord> records = file.records();
        jdbc.batchUpdate(
                "INSERT INTO file_records (request_id, file_id, business_date, payment_id,"
                        + " operation, status, amount, currency, acquirer_reference, processed_at,"
                        + " authorization_code, card_brand, card_last4, decline_code)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                records,
                500,
                (ps, r) -> {
                    ps.setString(1, r.requestId());
                    ps.setLong(2, fileId);
                    ps.setObject(3, file.businessDate());
                    ps.setBytes(4, Binary.bytes(PublicIds.decode(IdPrefix.PAYMENT, r.paymentId())));
                    ps.setString(5, r.operation());
                    ps.setString(6, r.status());
                    ps.setObject(7, r.amount());
                    ps.setString(8, r.currency());
                    ps.setString(9, r.acquirerReference());
                    ps.setTimestamp(10, Timestamp.from(r.processedAt()));
                    ps.setString(11, r.authorizationCode());
                    ps.setString(12, r.cardBrand());
                    ps.setString(13, r.cardLast4());
                    ps.setString(14, r.declineCode());
                });
    }
}
