package com.paystream.security.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class OperatorTokensTest {

    // TEST-ONLY tokens.
    static final String ALICE = "pso_alice_" + "A".repeat(43);
    static final String OPS_1 = "pso_ops-1_" + "z".repeat(42) + "-";

    @Test
    void theHashIsSha256OfTheWholeToken() {
        assertThat(OperatorTokens.hashHex("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void aConfiguredTokenAuthenticatesAsItsOperator() {
        OperatorTokens t =
                OperatorTokens.parse(
                        " alice:"
                                + OperatorTokens.hashHex(ALICE)
                                + " ,ops-1:"
                                + OperatorTokens.hashHex(OPS_1));
        assertThat(t.size()).isEqualTo(2);
        assertThat(t.authenticate(ALICE)).hasValue("alice");
        assertThat(t.authenticate(OPS_1)).hasValue("ops-1");
    }

    @Test
    void anythingElseIsNobody() {
        OperatorTokens t = OperatorTokens.parse("alice:" + OperatorTokens.hashHex(ALICE));
        assertThat(t.authenticate(null)).isEmpty();
        assertThat(t.authenticate("")).isEmpty();
        assertThat(t.authenticate("pso_alice_" + "B".repeat(43))).as("wrong secret").isEmpty();
        assertThat(t.authenticate("pso_bob_" + "A".repeat(43))).as("unknown operator").isEmpty();
        assertThat(t.authenticate(ALICE + "A")).as("too long").isEmpty();
        assertThat(t.authenticate(ALICE.substring(1))).as("prefix").isEmpty();
        assertThat(t.authenticate(" " + ALICE)).isEmpty();
        // Alice's secret under another configured name: the name is part of what is hashed.
        OperatorTokens two =
                OperatorTokens.parse(
                        "alice:"
                                + OperatorTokens.hashHex(ALICE)
                                + ",mallory:"
                                + OperatorTokens.hashHex("pso_mallory_" + "M".repeat(43)));
        assertThat(two.authenticate("pso_mallory_" + "A".repeat(43))).isEmpty();
    }

    @Test
    void blankMeansNoOperators() {
        assertThat(OperatorTokens.parse(null).isEmpty()).isTrue();
        assertThat(OperatorTokens.parse("  ").isEmpty()).isTrue();
        assertThat(OperatorTokens.parse("").authenticate(ALICE)).isEmpty();
    }

    @Test
    void malformedConfigurationFailsWithoutEchoingIt() {
        String hash = OperatorTokens.hashHex(ALICE);
        for (String bad :
                new String[] {
                    "alice", // no hash
                    "alice:" + hash.substring(1), // short
                    "alice:" + hash.toUpperCase(), // hex must be lower case
                    "Alice:" + hash,
                    "al_ice:" + hash, // '_' separates the token's parts
                    "a:" + hash, // too short
                    ALICE, // a token pasted instead of its hash
                    "alice:" + hash + ",", // empty entry
                }) {
            assertThatThrownBy(() -> OperatorTokens.parse(bad))
                    .as(bad)
                    .isInstanceOf(IllegalArgumentException.class)
                    .message()
                    .doesNotContain(ALICE)
                    .doesNotContain(hash);
        }
        assertThatThrownBy(() -> OperatorTokens.parse("alice:" + hash + ",alice:" + hash))
                .hasMessageContaining("listed twice");
    }

    @Test
    void outcomes() {
        assertThat(OperatorAudit.outcome(200)).isEqualTo("ok");
        assertThat(OperatorAudit.outcome(204)).isEqualTo("ok");
        assertThat(OperatorAudit.outcome(400)).isEqualTo("rejected");
        assertThat(OperatorAudit.outcome(401)).isEqualTo("refused");
        assertThat(OperatorAudit.outcome(403)).isEqualTo("refused");
        assertThat(OperatorAudit.outcome(503)).isEqualTo("failed");
    }
}
