package com.paystream.security;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.paystream.security.ops.OperatorAudit;
import java.util.List;
import org.slf4j.LoggerFactory;

/** The events written to {@code paystream.audit} while started, whatever the console format. */
final class AuditEvents {

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    void start() {
        appender.list.clear();
        appender.start();
        logger().addAppender(appender);
    }

    void stop() {
        logger().detachAppender(appender);
        appender.stop();
    }

    List<ILoggingEvent> events() {
        // Responses are written before the filter's finally block runs: give it a moment.
        long deadline = System.currentTimeMillis() + 500;
        int size = -1;
        while (System.currentTimeMillis() < deadline && size != appender.list.size()) {
            size = appender.list.size();
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return List.copyOf(appender.list);
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(OperatorAudit.LOGGER);
    }
}
