package com.paystream.merchant.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.merchant.support.AbstractIntegrationTest;
import com.paystream.merchant.support.TestPassports;
import java.util.Map;
import org.junit.jupiter.api.Test;

class UserManagementIT extends AbstractIntegrationTest {

    @Test
    void ownerAddsTeamMemberWhoCanLogIn() {
        Tenant t = registerTenant();
        String email = uniqueEmail();

        Response added = addUser(t.ownerPassport(), email, "DEVELOPER");

        assertThat(added.status()).isEqualTo(201);
        assertThat(added.body().path("role").asString()).isEqualTo("DEVELOPER");
        assertThat(get("/v1/merchants/me/users", t.ownerPassport()).body().path("data")).hasSize(2);
        assertThat(
                        post("/v1/auth/login", null, Map.of("email", email, "password", PASSWORD))
                                .status())
                .isEqualTo(200);
    }

    @Test
    void adminCannotCreateOrModifyOwners() {
        Tenant t = registerTenant();
        String adminPassport = t.passport("ADMIN");

        assertThat(addUser(adminPassport, uniqueEmail(), "OWNER").code())
                .isEqualTo("INSUFFICIENT_ROLE");
        assertThat(
                        patch(
                                        "/v1/merchants/me/users/" + t.ownerId(),
                                        adminPassport,
                                        Map.of("role", "VIEWER"))
                                .code())
                .isEqualTo("INSUFFICIENT_ROLE");
        assertThat(addUser(adminPassport, uniqueEmail(), "ADMIN").status()).isEqualTo(201);
    }

    @Test
    void developersAndViewersCannotManageUsers() {
        Tenant t = registerTenant();
        assertThat(get("/v1/merchants/me/users", t.passport("DEVELOPER")).code())
                .isEqualTo("INSUFFICIENT_ROLE");
        assertThat(addUser(t.passport("VIEWER"), uniqueEmail(), "VIEWER").status()).isEqualTo(403);
    }

    @Test
    void theLastActiveOwnerIsProtected() {
        Tenant t = registerTenant();

        Response demote =
                patch(
                        "/v1/merchants/me/users/" + t.ownerId(),
                        t.ownerPassport(),
                        Map.of("role", "ADMIN"));
        assertThat(demote.status()).isEqualTo(409);
        assertThat(demote.code()).isEqualTo("LAST_OWNER");
        assertThat(
                        patch(
                                        "/v1/merchants/me/users/" + t.ownerId(),
                                        t.ownerPassport(),
                                        Map.of("status", "DISABLED"))
                                .code())
                .isEqualTo("LAST_OWNER");

        // With a second owner, the first one can step down.
        addUser(t.ownerPassport(), uniqueEmail(), "OWNER");
        assertThat(
                        patch(
                                        "/v1/merchants/me/users/" + t.ownerId(),
                                        t.ownerPassport(),
                                        Map.of("role", "ADMIN"))
                                .status())
                .isEqualTo(200);
    }

    @Test
    void disablingAUserEndsTheirSessions() {
        Tenant t = registerTenant();
        String email = uniqueEmail();
        String userId = addUser(t.ownerPassport(), email, "VIEWER").body().path("id").asString();
        String refresh =
                post("/v1/auth/login", null, Map.of("email", email, "password", PASSWORD))
                        .body()
                        .path("refresh_token")
                        .asString();

        Response disabled =
                patch(
                        "/v1/merchants/me/users/" + userId,
                        t.ownerPassport(),
                        Map.of("status", "DISABLED"));

        assertThat(disabled.body().path("status").asString()).isEqualTo("DISABLED");
        assertThat(post("/v1/auth/refresh", null, Map.of("refresh_token", refresh)).status())
                .isEqualTo(401);
    }

    @Test
    void duplicateEmailAndCrossTenantAccess() {
        Tenant a = registerTenant();
        Tenant b = registerTenant();

        assertThat(addUser(a.ownerPassport(), b.ownerEmail(), "VIEWER").code())
                .isEqualTo("EMAIL_ALREADY_REGISTERED");
        assertThat(
                        patch(
                                        "/v1/merchants/me/users/" + b.ownerId(),
                                        a.ownerPassport(),
                                        Map.of("role", "VIEWER"))
                                .status())
                .isEqualTo(404);
    }

    @Test
    void auditLogIsPaginatedAndRestricted() {
        Tenant t = registerTenant();
        for (int i = 0; i < 3; i++) {
            addUser(t.ownerPassport(), uniqueEmail(), "VIEWER");
        } // 4 events in total, with registration

        Response first = get("/v1/audit-events?limit=3", t.ownerPassport());
        assertThat(first.body().path("data")).hasSize(3);
        assertThat(first.body().path("has_more").asBoolean()).isTrue();
        Response second =
                get(
                        "/v1/audit-events?limit=3&cursor="
                                + first.body().path("next_cursor").asString(),
                        t.ownerPassport());
        assertThat(second.body().path("data")).hasSize(1);
        assertThat(second.body().path("has_more").asBoolean()).isFalse();
        assertThat(second.body().path("data").get(0).path("action").asString())
                .isEqualTo("MERCHANT_REGISTERED");

        assertThat(get("/v1/audit-events", t.passport("DEVELOPER")).status()).isEqualTo(403);
        assertThat(get("/v1/audit-events?limit=0", t.ownerPassport()).status()).isEqualTo(400);
        assertThat(
                        get(
                                        "/v1/audit-events",
                                        TestPassports.apiKey(
                                                t.merchantId(),
                                                com.paystream.common.id.PublicIds.newId(
                                                        com.paystream.common.id.IdPrefix.API_KEY),
                                                "test"))
                                .status())
                .isEqualTo(403);
    }

    private Response addUser(String passport, String email, String role) {
        return post(
                "/v1/merchants/me/users",
                passport,
                Map.of("email", email, "password", PASSWORD, "role", role));
    }
}
