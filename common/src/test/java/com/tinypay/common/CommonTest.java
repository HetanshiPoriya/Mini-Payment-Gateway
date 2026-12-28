package com.tinypay.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tinypay.common.security.UrlGuard;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CommonTest {

    @ParameterizedTest
    @CsvSource({"4111111111111111,true", "5555555555554444,true", "4000000000000002,true",
            "4111111111111112,false", "41111x1111111111,false", "'',false"})
    void luhn(String pan, boolean valid) {
        assertThat(Luhn.valid(pan)).isEqualTo(valid);
    }

    @Test
    void masksCardNumbersButLeavesOtherNumbersAlone() {
        assertThat(PanMasker.mask("pan=4111111111111111, spaced 5555 5555 5555 4444."))
                .isEqualTo("pan=************1111, spaced ************4444.");
        assertThat(PanMasker.mask("amount 49900 ref TP261223AB at 1766478000")).contains("49900", "1766478000");
    }

    @ParameterizedTest
    @ValueSource(strings = {"4111 1111 1111 1111 12/30", "42 4111 1111 1111 1111", "4111111111111111 123",
            "2026-12-28 4111-1111-1111-1111 900"})
    void masksCardNumbersNextToOtherDigits(String text) {
        assertThat(PanMasker.mask(text)).contains("************").doesNotContain("4111");
    }

    @Test
    void sealedValuesRoundTripAndDetectTampering() {
        AesGcm aes = new AesGcm(Base64.getEncoder().encodeToString(Ids.bytes(32)));
        byte[] sealed = aes.seal("secret");
        assertThat(aes.open(sealed)).isEqualTo("secret");
        assertThat(aes.seal("secret")).isNotEqualTo(sealed);
        sealed[sealed.length - 1] ^= 1;
        assertThatThrownBy(() -> aes.open(sealed)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void signaturesVerifyOnlyForTheSamePayloadAndSecret() {
        String signature = Hmac.sha256Hex("secret", "order_1|pay_1");
        assertThat(Hmac.verify("secret", "order_1|pay_1", signature)).isTrue();
        assertThat(Hmac.verify("secret", "order_1|pay_2", signature)).isFalse();
        assertThat(Hmac.verify("other", "order_1|pay_1", signature)).isFalse();
        assertThat(Hmac.verify("secret", "order_1|pay_1", null)).isFalse();
    }

    @Test
    void checkoutTokenIsNotADashboardToken() {
        Tokens tokens = new Tokens("0123456789abcdef0123456789abcdef");
        String token = tokens.issue(Tokens.CHECKOUT, "order_1", Map.of(), Duration.ofMinutes(1));
        assertThat(tokens.verify(Tokens.CHECKOUT, token)).isPresent();
        assertThat(tokens.verify(Tokens.DASHBOARD, token)).isEmpty();
        assertThat(tokens.verify(Tokens.CHECKOUT, token + "x")).isEmpty();
        String expired = tokens.issue(Tokens.CHECKOUT, "order_1", Map.of(), Duration.ofSeconds(-1));
        assertThat(tokens.verify(Tokens.CHECKOUT, expired)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1/x", "http://localhost:8080", "http://10.1.2.3/", "http://192.168.0.1",
            "http://172.16.5.5", "http://169.254.169.254/latest/meta-data", "http://[::1]/", "http://[fd00::1]/",
            "http://0.0.0.0", "http://100.64.0.1", "http://[::ffff:10.0.0.1]/", "ftp://1.1.1.1/", "not a url",
            "http://user:pw@1.1.1.1/", "http://2130706433/", "http://192.0.0.192/latest/meta-data",
            "http://[::10.0.0.1]/", "http://[2001:0:a00:1::1]/", "http://1.1.1.1:99999/", "http://1.1.1.1:0/"})
    void rejectsUnsafeWebhookUrls(String url) {
        assertThat(new UrlGuard(Set.of()).problemWith(url)).isNotNull();
    }

    @Test
    void allowsPublicAddressesAndNamedExceptions() {
        assertThat(new UrlGuard(Set.of()).problemWith("https://1.1.1.1/hook")).isNull();
        assertThat(new UrlGuard(Set.of("localhost")).problemWith("http://localhost:7000/hook")).isNull();
    }
}
