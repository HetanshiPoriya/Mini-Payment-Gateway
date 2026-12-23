package com.tinypay.merchant;

import com.tinypay.common.AesGcm;
import com.tinypay.common.Hmac;
import com.tinypay.common.Ids;
import com.tinypay.common.web.ApiException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/** Merchant accounts: onboarding, mock KYC, settlement bank details, pricing and signing. */
@Service
public class MerchantService {

    private static final UUID STANDARD_PLAN = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final AesGcm encryption;
    private final MerchantProperties properties;

    public MerchantService(JdbcClient jdbc, PasswordEncoder passwords, AesGcm encryption,
            MerchantProperties properties) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.encryption = encryption;
        this.properties = properties;
    }

    public record Profile(UUID id, String email, String role, String businessName, String category, String website,
                          String kycStatus, String settlementLast4, String settlementIfsc, long maxTxnPaise,
                          String planName, int cardFeeBps, int upiFeeBps, int fixedFeePaise, int gstBps) {}

    public record Login(UUID id, String email, String passwordHash, String role) {}

    public record PayoutAccount(String kycStatus, String account, String ifsc) {}

    public record Plan(UUID id, String name, int cardFeeBps, int upiFeeBps, int fixedFeePaise, int gstBps) {}

    private static final String PROFILE = """
            SELECT m.id, m.email, m.role, m.business_name, m.category, m.website, m.kyc_status,
                   m.settlement_last4, m.settlement_ifsc, m.max_txn_paise, p.name AS plan_name,
                   p.card_fee_bps, p.upi_fee_bps, p.fixed_fee_paise, p.gst_bps
            FROM merchants m JOIN pricing_plans p ON p.id = m.pricing_plan_id
            """;

    public Profile create(String email, String password, String businessName, String category, String website,
            String role) {
        UUID id = UUID.randomUUID();
        String signingSecret = "tpsig_" + Ids.base62(40);
        try {
            jdbc.sql("""
                    INSERT INTO merchants (id, email, password_hash, role, business_name, category, website,
                                           pricing_plan_id, signing_secret_enc)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(id, normalise(email), passwords.encode(password), role, businessName, category, website,
                            STANDARD_PLAN, encryption.seal(signingSecret))
                    .update();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("email_taken", "An account with this email already exists");
        }
        return profile(id);
    }

    public Profile profile(UUID id) {
        return jdbc.sql(PROFILE + "WHERE m.id = ?").param(id).query(Profile.class).optional()
                .orElseThrow(() -> ApiException.notFound("merchant"));
    }

    public List<Profile> all() {
        return jdbc.sql(PROFILE + "ORDER BY m.created_at DESC LIMIT 200").query(Profile.class).list();
    }

    public Login findLogin(String email) {
        return jdbc.sql("SELECT id, email, password_hash, role FROM merchants WHERE email = ?")
                .param(normalise(email)).query(Login.class).optional().orElse(null);
    }

    public Login findLogin(UUID id) {
        return jdbc.sql("SELECT id, email, password_hash, role FROM merchants WHERE id = ?")
                .param(id).query(Login.class).single();
    }

    public Profile updateBankAccount(UUID id, String account, String ifsc) {
        jdbc.sql("""
                UPDATE merchants SET settlement_acct_enc = ?, settlement_last4 = ?, settlement_ifsc = ?
                WHERE id = ?""")
                .params(encryption.seal(account), account.substring(account.length() - 4), ifsc, id).update();
        return profile(id);
    }

    public Profile adminUpdate(UUID id, String kycStatus, UUID planId, Long maxTxnPaise) {
        profile(id);
        jdbc.sql("""
                UPDATE merchants SET kyc_status = COALESCE(:kyc, kyc_status),
                  pricing_plan_id = COALESCE((SELECT id FROM pricing_plans WHERE id = CAST(:plan AS uuid)), pricing_plan_id),
                  max_txn_paise = COALESCE(CAST(:max AS bigint), max_txn_paise)
                WHERE id = :id""")
                .param("kyc", kycStatus).param("plan", planId).param("max", maxTxnPaise).param("id", id).update();
        return profile(id);
    }

    public List<Plan> plans() {
        return jdbc.sql("SELECT id, name, card_fee_bps, upi_fee_bps, fixed_fee_paise, gst_bps FROM pricing_plans "
                + "ORDER BY name").query(Plan.class).list();
    }

    public String signingSecret(UUID id) {
        byte[] sealed = jdbc.sql("SELECT signing_secret_enc FROM merchants WHERE id = ?").param(id)
                .query((rs, n) -> rs.getBytes(1)).optional().orElseThrow(() -> ApiException.notFound("merchant"));
        return encryption.open(sealed);
    }

    /** Signs on behalf of the payments service, so the secret itself never leaves this service. */
    public String sign(UUID id, String payload) {
        return Hmac.sha256Hex(signingSecret(id), payload);
    }

    public PayoutAccount payoutAccount(UUID id) {
        return jdbc.sql("SELECT kyc_status, settlement_acct_enc, settlement_ifsc FROM merchants WHERE id = ?")
                .param(id)
                .query((rs, n) -> {
                    byte[] sealed = rs.getBytes(2);
                    return new PayoutAccount(rs.getString(1), sealed == null ? null : encryption.open(sealed),
                            rs.getString(3));
                })
                .optional().orElseThrow(() -> ApiException.notFound("merchant"));
    }

    @Scheduled(fixedDelay = 5_000)
    public void autoApproveKyc() {
        jdbc.sql("UPDATE merchants SET kyc_status = 'APPROVED' WHERE kyc_status = 'PENDING' "
                + "AND created_at < now() - make_interval(secs => ?)")
                .param(properties.kycAutoApproveAfter().toSeconds()).update();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void createAdmin() {
        if (findLogin(properties.adminEmail()) == null) {
            create(properties.adminEmail(), properties.adminPassword(), "TinyPay Operations", null, null, "ADMIN");
        }
    }

    private static String normalise(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
