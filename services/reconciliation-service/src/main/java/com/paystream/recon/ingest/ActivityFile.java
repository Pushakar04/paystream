package com.paystream.recon.ingest;

import java.time.LocalDate;
import java.util.List;

/** A closed activity file whose trailer matched its records: safe to use. */
public record ActivityFile(
        LocalDate businessDate, String sha256, List<FileRecord> records, long amountSum) {

    public ActivityFile {
        records = List.copyOf(records);
    }
}
