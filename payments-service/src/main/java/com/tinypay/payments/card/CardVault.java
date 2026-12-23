package com.tinypay.payments.card;

import com.tinypay.common.AesGcm;
import com.tinypay.common.Hmac;
import com.tinypay.common.Ids;
import com.tinypay.payments.PaymentsProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Swaps card numbers for tokens. Numbers are encrypted in a separate schema, reached through its own
 * database login that nothing else uses. The CVV is never written anywhere.
 */
@Component
public class CardVault implements DisposableBean {

    private final HikariDataSource dataSource;
    private final JdbcClient jdbc;
    private final AesGcm encryption;
    private final String fingerprintKey;

    public CardVault(PaymentsProperties properties) {
        PaymentsProperties.Vault vault = properties.vault();
        HikariConfig config = new HikariConfig();
        config.setPoolName("vault");
        config.setJdbcUrl(vault.url());
        config.setUsername(vault.username());
        config.setPassword(vault.password());
        config.setMaximumPoolSize(5);
        this.dataSource = new HikariDataSource(config);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/vault").load().migrate();
        this.jdbc = JdbcClient.create(dataSource);
        this.encryption = new AesGcm(vault.encryptionKey());
        this.fingerprintKey = properties.fingerprintKey();
    }

    public String tokenize(CardInput card) {
        byte[] iv = Ids.bytes(AesGcm.IV_BYTES);
        String token = "tok_" + Ids.base62(20);
        jdbc.sql("""
                INSERT INTO card_vault (token, iv, pan_enc, exp_month, exp_year, fingerprint, last4, network)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(token, iv, encryption.encrypt(iv, card.pan()), card.expMonth(), card.expYear(),
                        fingerprint(card.pan()), card.last4(), CardValidator.network(card.pan()))
                .update();
        return token;
    }

    /** For the bank call only. */
    public String detokenize(String token) {
        return jdbc.sql("SELECT iv, pan_enc FROM card_vault WHERE token = ?").param(token)
                .query((rs, n) -> encryption.decrypt(rs.getBytes(1), rs.getBytes(2))).single();
    }

    /** A keyed hash: recognises the same card again without revealing its number. */
    public String fingerprint(String pan) {
        return Hmac.sha256Hex(fingerprintKey, pan);
    }

    @Override
    public void destroy() {
        dataSource.close();
    }
}
