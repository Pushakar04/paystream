package com.paystream.notification.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.common.log.SecretRedactor;
import com.paystream.notification.support.AbstractNotificationIT;
import com.paystream.test.passport.TestPassports;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * F13-e for webhook signing secrets (phase-13 §2.4): create, rotate twice, a bad request and a
 * delete. None of the secrets, and no mask, may appear in the logs.
 */
@ExtendWith(OutputCaptureExtension.class)
class LogCanaryIT extends AbstractNotificationIT {

    static final String PATH = "/v1/webhook-endpoints";

    @Test
    void noWebhookSecretReachesTheLogs(CapturedOutput output) {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String key = TestPassports.apiKey(merchant, PublicIds.newId(IdPrefix.API_KEY), "test");
        List<String> secrets = new ArrayList<>();

        Response created =
                call(
                        "POST",
                        PATH,
                        key,
                        Map.of(
                                "url",
                                "https://hooks.example.com/canary",
                                "enabled_events",
                                List.of("*")));
        assertThat(created.status()).isEqualTo(201);
        String id = created.text("id");
        secrets.add(created.text("secret"));

        for (int i = 0; i < 2; i++) {
            Response rotated =
                    call(
                            "POST",
                            PATH + "/" + id + "/rotate-secret",
                            key,
                            Map.of("expire_previous_in", "PT1H"));
            assertThat(rotated.status()).isEqualTo(200);
            secrets.add(rotated.text("secret"));
        }
        // A body the service can't read, carrying a secret.
        assertThat(
                        call("POST", PATH, key, Map.of("url", Map.of("secret", secrets.get(0))))
                                .status())
                .isEqualTo(400);
        assertThat(call("DELETE", PATH + "/" + id, key, null).status()).isEqualTo(204);

        String logs = output.getAll();
        for (String secret : secrets) {
            assertThat(secret).startsWith("whsec_");
            assertThat(logs)
                    .as("a webhook secret reached the logs")
                    .doesNotContain(secret.substring(6));
        }
        assertThat(logs).doesNotContain(SecretRedactor.MASK);
    }
}
