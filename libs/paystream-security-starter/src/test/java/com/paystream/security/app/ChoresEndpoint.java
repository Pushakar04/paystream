package com.paystream.security.app;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.stereotype.Component;

/** An operator endpoint like reporting's projections: a read and a write with an action. */
@Component
@Endpoint(id = "chores")
public class ChoresEndpoint {

    public static final AtomicInteger WRITES = new AtomicInteger();

    @ReadOperation
    public Map<String, Object> view() {
        return Map.of("writes", WRITES.get());
    }

    @WriteOperation
    public Map<String, Object> run(String action) {
        return Map.of("action", action, "writes", WRITES.incrementAndGet());
    }
}
