package com.paystream.merchant.api;

/**
 * Countries Paystream onboards merchants from. An allow-list, not "any ISO code": each country
 * brings regulatory work (KYC, tax, settlement), so it is added deliberately.
 */
final class Countries {

    static final String PATTERN = "IN|US|GB|SG|AE|AU|CA|DE|FR|NL|JP";

    private Countries() {}
}
