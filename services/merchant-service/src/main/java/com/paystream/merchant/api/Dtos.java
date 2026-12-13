package com.paystream.merchant.api;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.merchant.domain.ApiKey;
import com.paystream.merchant.domain.AuditEvent;
import com.paystream.merchant.domain.Merchant;
import com.paystream.merchant.domain.MerchantUser;
import com.paystream.merchant.security.ApiKeyFormat;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;

/**
 * Request and response bodies. JSON names are snake_case (global naming strategy). Requests only
 * check shape here; business rules (password policy, roles) live in the application layer.
 *
 * <p>Response records are built from entities by static factories, so entities are never serialized
 * directly (that would leak fields like {@code password_hash} the moment one is added).
 */
public final class Dtos {

    private Dtos() {}

    // ---- Registration ----

    public record RegisterRequest(
            @NotBlank @Size(min = 2, max = 100) String displayName,
            @Size(max = 200) String legalName,
            @NotNull @Pattern(regexp = Countries.PATTERN, message = "is not a supported country") String country,
            @NotNull @Pattern(regexp = "INR|USD", message = "must be INR or USD") String defaultCurrency,
            @NotNull @Valid OwnerRequest owner) {}

    public record OwnerRequest(
            @NotBlank @Email @Size(max = 254) String email, @NotNull String password) {
        @Override
        public String toString() {
            return "OwnerRequest[redacted]";
        }
    }

    public record RegisterResponse(MerchantResponse merchant, UserResponse owner) {}

    public record MerchantResponse(
            String id,
            String displayName,
            String legalName,
            String country,
            String defaultCurrency,
            String status,
            boolean liveModeEnabled,
            Instant createdAt) {
        static MerchantResponse of(Merchant m) {
            return new MerchantResponse(
                    m.publicId(),
                    m.getDisplayName(),
                    m.getLegalName(),
                    m.getCountry(),
                    m.getDefaultCurrency(),
                    m.getStatus().name(),
                    m.isLiveModeEnabled(),
                    m.getCreatedAt());
        }
    }

    // ---- Users ----

    public record UserResponse(
            String id,
            String email,
            String role,
            String status,
            Instant lastLoginAt,
            Instant createdAt) {
        static UserResponse of(MerchantUser u) {
            return new UserResponse(
                    u.publicId(),
                    u.getEmail(),
                    u.getRole().name(),
                    u.getStatus().name(),
                    u.getLastLoginAt(),
                    u.getCreatedAt());
        }
    }

    public record AddUserRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotNull String password,
            @NotNull @Pattern(regexp = "OWNER|ADMIN|DEVELOPER|VIEWER") String role) {
        @Override
        public String toString() {
            return "AddUserRequest[" + role + "]";
        }
    }

    public record UpdateUserRequest(
            @Pattern(regexp = "OWNER|ADMIN|DEVELOPER|VIEWER") String role,
            @Pattern(regexp = "ACTIVE|DISABLED") String status) {}

    public record ListResponse<T>(List<T> data) {}

    // ---- Auth ----

    public record LoginRequest(
            @NotBlank @Size(max = 254) String email, @NotNull @Size(max = 1024) String password) {
        @Override
        public String toString() {
            return "LoginRequest[redacted]";
        }
    }

    public record RefreshRequest(@NotBlank @Size(max = 128) String refreshToken) {
        @Override
        public String toString() {
            return "RefreshRequest[redacted]";
        }
    }

    public record TokenResponse(
            String accessToken,
            String tokenType,
            long expiresIn,
            String refreshToken,
            long refreshExpiresIn) {
        @Override
        public String toString() {
            return "TokenResponse[redacted]";
        }
    }

    // ---- API keys ----

    public record CreateApiKeyRequest(
            @NotBlank @Size(max = 64) String name,
            @NotNull @Pattern(regexp = "test|live", message = "must be 'test' or 'live'") String mode) {}

    public record RotateApiKeyRequest(@Min(0) @Max(168) Integer expirePreviousInHours) {}

    public record ApiKeyResponse(
            String id,
            String name,
            String mode,
            String prefix,
            String status,
            Instant expiresAt,
            Instant lastUsedAt,
            Instant createdAt) {
        static ApiKeyResponse of(ApiKey k, Instant now) {
            return new ApiKeyResponse(
                    k.publicId(),
                    k.getName(),
                    k.getMode().lower(),
                    ApiKeyFormat.displayPrefix(k.getMode(), k.getKeyPrefix()),
                    k.displayStatus(now),
                    k.getExpiresAt(),
                    k.getLastUsedAt(),
                    k.getCreatedAt());
        }
    }

    /** The only response that ever contains a key's secret. */
    public record CreatedApiKeyResponse(
            String id,
            String name,
            String mode,
            String prefix,
            String secret,
            String status,
            Instant createdAt,
            String warning) {
        static CreatedApiKeyResponse of(ApiKey k, String plaintext) {
            return new CreatedApiKeyResponse(
                    k.publicId(),
                    k.getName(),
                    k.getMode().lower(),
                    ApiKeyFormat.displayPrefix(k.getMode(), k.getKeyPrefix()),
                    plaintext,
                    k.getStatus().name(),
                    k.getCreatedAt(),
                    "Store this secret now. It will not be shown again.");
        }

        @Override
        public String toString() {
            return "CreatedApiKeyResponse[" + prefix + "]";
        }
    }

    // ---- Internal verification (gateway) ----

    public record VerifyApiKeyRequest(@NotBlank @Size(max = 128) String apiKey) {
        @Override
        public String toString() {
            return "VerifyApiKeyRequest[redacted]";
        }
    }

    /** What the gateway needs to build a passport and cache the result. */
    public record VerifyApiKeyResponse(
            String keyId, String merchantId, String mode, Instant expiresAt) {}

    // ---- Audit ----

    public record AuditEventResponse(
            String id,
            String action,
            String actorType,
            String actorId,
            String targetType,
            String targetId,
            String ipAddress,
            String requestId,
            Map<String, Object> details,
            Instant createdAt) {
        @SuppressWarnings("unchecked")
        static AuditEventResponse of(AuditEvent e, ObjectMapper mapper) {
            return new AuditEventResponse(
                    e.publicId(),
                    e.getAction().name(),
                    e.getActorType().name(),
                    publicId(actorPrefix(e.getActorType()), e.getActorId()),
                    e.getTargetType(),
                    publicId(targetPrefix(e.getTargetType()), e.getTargetId()),
                    e.getIpAddress(),
                    e.getRequestId(),
                    e.getDetails() == null ? Map.of() : mapper.readValue(e.getDetails(), Map.class),
                    e.getCreatedAt());
        }
    }

    private static IdPrefix actorPrefix(AuditEvent.ActorType type) {
        return switch (type) {
            case USER -> IdPrefix.MERCHANT_USER;
            case API_KEY -> IdPrefix.API_KEY;
            case SYSTEM -> null;
        };
    }

    private static IdPrefix targetPrefix(String targetType) {
        return switch (targetType == null ? "" : targetType) {
            case "merchant" -> IdPrefix.MERCHANT;
            case "user" -> IdPrefix.MERCHANT_USER;
            case "api_key" -> IdPrefix.API_KEY;
            default -> null;
        };
    }

    private static String publicId(IdPrefix prefix, UUID id) {
        return prefix == null || id == null ? null : PublicIds.encode(prefix, id);
    }

    public record AuditPageResponse(
            List<AuditEventResponse> data, boolean hasMore, String nextCursor) {}
}
