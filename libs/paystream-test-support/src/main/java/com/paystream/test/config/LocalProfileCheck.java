package com.paystream.test.config;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.context.ApplicationListener;

/**
 * F13-g against a service's real configuration files (phase-13 §2.5): start the application with
 * the {@code local} profile and stop it as soon as the environment is ready, after the
 * local-profile guard has run. Nothing connects to anything.
 */
public final class LocalProfileCheck {

    private LocalProfileCheck() {}

    /** Thrown by the test listener once the guard has passed: the environment was accepted. */
    static final class EnvironmentAccepted extends RuntimeException {
        EnvironmentAccepted() {
            super("environment accepted", null, false, false);
        }
    }

    /** The service's own application-local.yml passes the guard. */
    public static void assertLaptopConfigurationPasses(Class<?> application) {
        assertThatThrownBy(() -> start(application))
                .as("the guard accepts %s's application-local.yml", application.getSimpleName())
                .isInstanceOf(EnvironmentAccepted.class);
    }

    /**
     * Overriding one setting (for example {@code DB_HOST=db.internal}) with a real address stops
     * startup, and the message names the property and the host.
     */
    public static void assertRemoteHostIsRefused(
            Class<?> application, String setting, String value, String property, String host) {
        assertThatThrownBy(() -> start(application, "--" + setting + "=" + value))
                .as("%s with %s=%s", application.getSimpleName(), setting, value)
                .isNotInstanceOf(EnvironmentAccepted.class)
                .hasStackTraceContaining("Profile 'local' is for this machine only")
                .hasStackTraceContaining(property + " points to " + host);
    }

    private static void start(Class<?> application, String... extraArgs) {
        SpringApplication app = new SpringApplication(application);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        app.addListeners(
                (ApplicationListener<ApplicationEnvironmentPreparedEvent>)
                        event -> {
                            throw new EnvironmentAccepted();
                        });
        List<String> args = new ArrayList<>(List.of("--spring.profiles.active=local"));
        args.addAll(List.of(extraArgs));
        app.run(args.toArray(String[]::new));
    }
}
