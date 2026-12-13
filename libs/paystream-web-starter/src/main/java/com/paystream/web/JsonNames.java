package com.paystream.web;

/**
 * The public API uses snake_case JSON while Java fields are camelCase. Validation errors must
 * report the name the client actually sent ({@code merchant_reference}, not {@code
 * merchantReference}).
 */
final class JsonNames {

    private JsonNames() {}

    /** {@code paymentMethod.cardLast4} becomes {@code payment_method.card_last4}. */
    static String toSnakeCase(String camel) {
        StringBuilder out = new StringBuilder(camel.length() + 8);
        for (int i = 0; i < camel.length(); i++) {
            char c = camel.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0 && camel.charAt(i - 1) != '.') {
                    out.append('_');
                }
                out.append(Character.toLowerCase(c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
