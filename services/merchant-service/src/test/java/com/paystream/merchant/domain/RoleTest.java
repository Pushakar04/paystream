package com.paystream.merchant.domain;

import static com.paystream.merchant.domain.Permission.MANAGE_LIVE_KEYS;
import static com.paystream.merchant.domain.Permission.MANAGE_TEST_KEYS;
import static com.paystream.merchant.domain.Permission.MANAGE_USERS;
import static com.paystream.merchant.domain.Permission.VIEW_API_KEYS;
import static com.paystream.merchant.domain.Permission.VIEW_AUDIT_LOG;
import static com.paystream.merchant.domain.Permission.VIEW_MERCHANT;
import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.merchant.security.MerchantAccess;
import com.paystream.security.Caller;
import com.paystream.security.PassportClaims;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** The authorization matrix (Phase 2 design §6.5), cell by cell. */
class RoleTest {

    private static final Map<Role, Set<Permission>> EXPECTED =
            Map.of(
                    Role.OWNER, EnumSet.allOf(Permission.class),
                    Role.ADMIN, EnumSet.allOf(Permission.class),
                    Role.DEVELOPER, EnumSet.of(VIEW_MERCHANT, VIEW_API_KEYS, MANAGE_TEST_KEYS),
                    Role.VIEWER, EnumSet.of(VIEW_MERCHANT, VIEW_API_KEYS));

    @Test
    void everyRolePermissionCellMatchesTheDesign() {
        for (Role role : Role.values()) {
            for (Permission p : Permission.values()) {
                assertThat(role.can(p))
                        .as("%s %s", role, p)
                        .isEqualTo(EXPECTED.get(role).contains(p));
            }
        }
    }

    @Test
    void apiKeyCallersCanOnlyViewTheMerchant() {
        Caller key =
                new Caller(
                        Caller.Type.API_KEY,
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        null,
                        ApiKeyMode.LIVE,
                        null);
        assertThat(EnumSet.allOf(Permission.class).stream().filter(p -> MerchantAccess.can(key, p)))
                .containsExactly(VIEW_MERCHANT);
    }

    @Test
    void serviceCallersHaveNoDashboardPermissions() {
        Caller svc = new Caller(Caller.Type.SERVICE, null, null, null, null, null);
        assertThat(EnumSet.allOf(Permission.class).stream().filter(p -> MerchantAccess.can(svc, p)))
                .isEmpty();
    }

    @Test
    void userCallersGetTheirRolesPermissions() {
        Caller dev =
                new Caller(
                        Caller.Type.USER,
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "DEVELOPER",
                        null,
                        null);
        assertThat(MerchantAccess.role(dev)).isEqualTo(Role.DEVELOPER);
        assertThat(EnumSet.allOf(Permission.class).stream().filter(p -> MerchantAccess.can(dev, p)))
                .containsExactlyInAnyOrderElementsOf(EXPECTED.get(Role.DEVELOPER));
    }

    /**
     * The passport converter (paystream-security-starter) admits only these role names. If they
     * drift apart, a valid user is rejected (401) or {@code Role.valueOf} fails: fail here instead.
     */
    @Test
    void roleNamesMatchThePassportContract() {
        assertThat(Arrays.stream(Role.values()).map(Role::name).collect(Collectors.toSet()))
                .isEqualTo(PassportClaims.KNOWN_ROLES);
    }

    @Test
    void onlyOwnersAssignOwners() {
        assertThat(Role.OWNER.canAssign(Role.OWNER)).isTrue();
        assertThat(Role.ADMIN.canAssign(Role.OWNER)).isFalse();
        assertThat(Role.ADMIN.canAssign(Role.ADMIN)).isTrue();
        assertThat(Role.ADMIN.canAssign(Role.VIEWER)).isTrue();
        assertThat(Role.DEVELOPER.canAssign(Role.VIEWER)).isFalse();
    }

    @Test
    void keyPermissionDependsOnMode() {
        assertThat(Permission.manageKeys(ApiKeyMode.TEST)).isEqualTo(MANAGE_TEST_KEYS);
        assertThat(Permission.manageKeys(ApiKeyMode.LIVE)).isEqualTo(MANAGE_LIVE_KEYS);
        assertThat(Role.ADMIN.can(MANAGE_USERS) && Role.ADMIN.can(VIEW_AUDIT_LOG)).isTrue();
    }
}
