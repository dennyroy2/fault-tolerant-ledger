package com.dennyroy.ledger_service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Deliberately failing test to prove CI turns red (Phase 0, Step 6). Reverted next commit. */
class DeliberatelyBrokenTest {

    @Test
    void ciMustFailOnThis() {
        assertThat(1 + 1).as("deliberate CI failure").isEqualTo(3);
    }
}
