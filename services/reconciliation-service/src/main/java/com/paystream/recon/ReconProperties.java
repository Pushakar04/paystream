package com.paystream.recon;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code paystream.recon.*} (phase-09 §5.3).
 *
 * @param filesDir where the acquirer's closed {@code activity-<date>.csv} files appear
 * @param pollInterval how often to look for a new file (each new file triggers a run)
 * @param scheduleEnabled off in tests that drive ingest and runs directly
 */
@ConfigurationProperties("paystream.recon")
public record ReconProperties(
        Path filesDir, Duration pollInterval, boolean scheduleEnabled, Consumer consumer) {

    public ReconProperties {
        if (filesDir == null || pollInterval == null || consumer == null) {
            throw new IllegalStateException("paystream.recon settings are incomplete");
        }
    }

    /** The projection consumer (one group over replies, payment events and ledger events). */
    public record Consumer(
            boolean enabled, int concurrency, Duration retryInitial, Duration retryMax) {

        public Consumer {
            if (concurrency < 1 || retryInitial == null || retryMax == null) {
                throw new IllegalStateException("paystream.recon.consumer settings are invalid");
            }
        }
    }
}
