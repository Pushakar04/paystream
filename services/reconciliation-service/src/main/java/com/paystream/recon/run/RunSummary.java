package com.paystream.recon.run;

import java.time.LocalDate;

/**
 * What one run concluded.
 *
 * @param run {@code 0} when there was nothing to run on (no file ingested yet)
 * @param resolved new resolutions
 * @param opened discrepancies new or open again
 * @param closed discrepancies this run no longer finds
 * @param openAfter discrepancies open when the run ended
 * @param announced resolutions announced by this run (new ones, and older ones that waited)
 */
public record RunSummary(
        long run,
        String trigger,
        LocalDate upTo,
        int matched,
        int awaiting,
        int resolved,
        int opened,
        int closed,
        int openAfter,
        int announced) {

    static RunSummary none(String trigger) {
        return new RunSummary(0, trigger, null, 0, 0, 0, 0, 0, 0, 0);
    }
}
