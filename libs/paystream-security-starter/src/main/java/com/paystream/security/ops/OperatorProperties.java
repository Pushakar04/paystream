package com.paystream.security.ops;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code paystream.ops.*}.
 *
 * @param operators {@code name:<sha256 hex of the token>} pairs, comma separated; from a secret
 *     ({@code PAYSTREAM_OPERATORS}). Blank: no operator access at all (fail closed)
 */
@ConfigurationProperties("paystream.ops")
public record OperatorProperties(String operators) {}
