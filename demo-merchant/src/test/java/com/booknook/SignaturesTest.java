package com.booknook;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class SignaturesTest {

    @Test
    void webhooksAreAcceptedOnlyWhenGenuineAndRecent() {
        Instant now = Instant.ofEpochSecond(1_766_478_123);
        String body = "{\"id\":\"evt_1\"}";
        String ts = "1766478123";
        String good = Signatures.hmac("whsec", ts + "." + body);
        assertThat(Signatures.webhookIsGenuine("whsec", ts, body, good, now)).isTrue();
        assertThat(Signatures.webhookIsGenuine("whsec", ts, body + " ", good, now)).as("tampered").isFalse();
        assertThat(Signatures.webhookIsGenuine("other", ts, body, good, now)).isFalse();
        assertThat(Signatures.webhookIsGenuine("whsec", ts, body, good, now.plusSeconds(301))).as("replayed").isFalse();
        assertThat(Signatures.webhookIsGenuine("whsec", "1766478124", body, good, now)).isFalse();
        assertThat(Signatures.webhookIsGenuine("whsec", "x", body, good, now)).isFalse();
    }

    @Test
    void redirectSignatureCoversBothIds() {
        String good = Signatures.hmac("s", "order_1|pay_1");
        assertThat(Signatures.redirectIsGenuine("s", "order_1", "pay_1", good)).isTrue();
        assertThat(Signatures.redirectIsGenuine("s", "order_1", "pay_2", good)).isFalse();
        assertThat(Signatures.redirectIsGenuine("s", "order_1", "pay_1", null)).isFalse();
    }
}
