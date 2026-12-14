package com.paystream.merchant.security;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.merchant.domain.Role;
import java.util.Collection;
import java.util.List;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;

/**
 * Turns a verified passport JWT into a {@link Caller}. The signature, issuer, audience and expiry
 * were already checked by the decoder; this validates the claims' <i>shape</i>. Anything unexpected
 * is a 401: a passport we can't fully understand is not trusted at all.
 *
 * <p>Passport claims: {@code typ} USER | API_KEY | SERVICE, {@code sub} usr_/key_/svc_ id, {@code
 * mer} mer_ id, {@code roles} [role] for users, {@code mode} test|live for API keys.
 */
public class PassportAuthenticationConverter
        implements Converter<Jwt, AbstractAuthenticationToken> {

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        Caller caller = toCaller(jwt);
        Collection<GrantedAuthority> authorities =
                List.of(new SimpleGrantedAuthority("CALLER_" + caller.type().name()));
        return new PassportAuthentication(caller, jwt, authorities);
    }

    static Caller toCaller(Jwt jwt) {
        try {
            String typ = required(jwt, "typ");
            String clientIp = jwt.getClaimAsString("cip");
            return switch (typ) {
                case "USER" -> {
                    List<String> roles = jwt.getClaimAsStringList("roles");
                    if (roles == null || roles.size() != 1) {
                        throw invalid("roles");
                    }
                    yield new Caller(
                            Caller.Type.USER,
                            PublicIds.decode(IdPrefix.MERCHANT_USER, jwt.getSubject()),
                            PublicIds.decode(IdPrefix.MERCHANT, required(jwt, "mer")),
                            Role.valueOf(roles.getFirst()),
                            null,
                            clientIp);
                }
                case "API_KEY" ->
                        new Caller(
                                Caller.Type.API_KEY,
                                PublicIds.decode(IdPrefix.API_KEY, jwt.getSubject()),
                                PublicIds.decode(IdPrefix.MERCHANT, required(jwt, "mer")),
                                null,
                                ApiKeyMode.fromLower(required(jwt, "mode")),
                                clientIp);
                case "SERVICE" -> {
                    if (jwt.getSubject() == null || !jwt.getSubject().startsWith("svc_")) {
                        throw invalid("sub");
                    }
                    yield new Caller(Caller.Type.SERVICE, null, null, null, null, null);
                }
                case "ANONYMOUS" ->
                        new Caller(Caller.Type.ANONYMOUS, null, null, null, null, clientIp);
                default -> throw invalid("typ");
            };
        } catch (InvalidBearerTokenException e) {
            throw e;
        } catch (RuntimeException e) { // bad id, unknown role/mode, wrong claim type...
            throw new InvalidBearerTokenException("Malformed passport claims");
        }
    }

    private static String required(Jwt jwt, String claim) {
        String value = jwt.getClaimAsString(claim);
        if (value == null || value.isBlank()) {
            throw invalid(claim);
        }
        return value;
    }

    private static InvalidBearerTokenException invalid(String claim) {
        return new InvalidBearerTokenException("Passport claim '" + claim + "' is invalid");
    }

    /** Authentication whose principal is the {@link Caller}. */
    public static final class PassportAuthentication extends AbstractAuthenticationToken {
        private final Caller caller;
        private final Jwt jwt;

        PassportAuthentication(
                Caller caller, Jwt jwt, Collection<? extends GrantedAuthority> authorities) {
            super(authorities);
            this.caller = caller;
            this.jwt = jwt;
            setAuthenticated(true);
        }

        @Override
        public Object getCredentials() {
            return jwt;
        }

        @Override
        public Caller getPrincipal() {
            return caller;
        }
    }
}
