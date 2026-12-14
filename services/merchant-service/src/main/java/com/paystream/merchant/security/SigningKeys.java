package com.paystream.merchant.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import java.text.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The EC P-256 key pair that signs dashboard access tokens (ES256).
 *
 * <p>ES256 rather than HS256: with a shared HMAC secret, everyone who can <i>verify</i> tokens (the
 * gateway, later other services) could also <i>mint</i> them. With a key pair, verifiers get only
 * the public key, published at {@code /.well-known/jwks.json}.
 */
public class SigningKeys {

    private static final Logger log = LoggerFactory.getLogger(SigningKeys.class);

    private final ECKey signingKey;

    public SigningKeys(SecurityProperties.AccessToken props) {
        this.signingKey = load(props);
    }

    private static ECKey load(SecurityProperties.AccessToken props) {
        String jwk = props.signingJwk();
        if (jwk != null && !jwk.isBlank()) {
            try {
                ECKey key = ECKey.parse(jwk);
                if (!key.isPrivate()
                        || !Curve.P_256.equals(key.getCurve())
                        || key.getKeyID() == null) {
                    throw new IllegalStateException(
                            "Access-token signing JWK must be a private P-256 key with a kid");
                }
                return key;
            } catch (ParseException e) {
                throw new IllegalStateException(
                        "Access-token signing JWK is not valid JSON/JWK", e);
            }
        }
        if (!props.allowEphemeralKey()) {
            throw new IllegalStateException(
                    "paystream.security.access-token.signing-jwk is required"
                            + " (ephemeral keys are only allowed in local/test profiles)");
        }
        log.warn("Using an EPHEMERAL access-token signing key: tokens die on restart (dev only)");
        // A fresh random kid per start: verifiers that cached the previous key see an unknown
        // kid and refetch the JWKS, instead of failing signature checks with a stale key.
        return generate("ephemeral-" + java.util.UUID.randomUUID().toString().substring(0, 8));
    }

    public static ECKey generate(String keyId) {
        try {
            return new ECKeyGenerator(Curve.P_256).keyID(keyId).keyUse(KeyUse.SIGNATURE).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    public ECKey signingKey() {
        return signingKey;
    }

    /** Public half only: what {@code /.well-known/jwks.json} serves. */
    public JWKSet publicJwkSet() {
        return new JWKSet(signingKey.toPublicJWK());
    }
}
