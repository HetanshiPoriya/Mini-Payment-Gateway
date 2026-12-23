package com.tinypay.merchant;

import com.tinypay.common.Hmac;
import com.tinypay.common.Ids;
import com.tinypay.common.Tokens;
import com.tinypay.common.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dashboard login. The access token is a short-lived JWT kept in page memory; the refresh token is
 * an HttpOnly, SameSite=Strict cookie that is replaced each time it is used.
 */
@RestController
@RequestMapping("/dashboard/auth")
public class AuthController {

    private static final Duration ACCESS_TTL = Duration.ofMinutes(15);
    private static final Duration REFRESH_TTL = Duration.ofDays(7);
    private static final String COOKIE = "tp_refresh";

    private final MerchantService merchants;
    private final PasswordEncoder passwords;
    private final Tokens tokens;
    private final JdbcClient jdbc;
    private final boolean secureCookies;
    private final String dummyHash;

    public AuthController(MerchantService merchants, PasswordEncoder passwords, Tokens tokens, JdbcClient jdbc,
            MerchantProperties properties) {
        this.merchants = merchants;
        this.passwords = passwords;
        this.tokens = tokens;
        this.jdbc = jdbc;
        this.secureCookies = properties.secureCookies();
        this.dummyHash = passwords.encode("no-such-account");
    }

    public record SignupRequest(@NotBlank @Email @Size(max = 255) String email,
                                @NotBlank @Size(min = 8, max = 72) String password,
                                @NotBlank @Size(max = 150) String businessName,
                                @Size(max = 50) String category, @Size(max = 255) String website) {}

    public record LoginRequest(@NotBlank String email, @NotBlank String password) {}

    public record Session(String accessToken, long expiresIn, String role) {}

    @PostMapping("/signup")
    ResponseEntity<Session> signup(@Valid @RequestBody SignupRequest r) {
        var profile = merchants.create(r.email(), r.password(), r.businessName(), r.category(), r.website(),
                "MERCHANT");
        return session(201, profile.id(), profile.role());
    }

    @PostMapping("/login")
    ResponseEntity<Session> login(@Valid @RequestBody LoginRequest r) {
        var login = merchants.findLogin(r.email());
        // Hash even when the account is unknown, so timing does not reveal which emails exist.
        boolean ok = passwords.matches(r.password(), login == null ? dummyHash : login.passwordHash());
        if (login == null || !ok) {
            throw ApiException.unauthorized("invalid_login", "Wrong email or password");
        }
        return session(200, login.id(), login.role());
    }

    @PostMapping("/refresh")
    ResponseEntity<Session> refresh(@CookieValue(name = COOKIE, required = false) String cookie) {
        UUID merchantId = consume(cookie);
        if (merchantId == null) {
            throw ApiException.unauthorized("session_expired", "Please log in again");
        }
        return session(200, merchantId, merchants.findLogin(merchantId).role());
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(@CookieValue(name = COOKIE, required = false) String cookie) {
        consume(cookie);
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString()).build();
    }

    private UUID consume(String cookie) {
        if (cookie == null) {
            return null;
        }
        return jdbc.sql("DELETE FROM refresh_tokens WHERE token_hash = ? AND expires_at > now() RETURNING merchant_id")
                .param(Hmac.hash(cookie)).query(UUID.class).optional().orElse(null);
    }

    private ResponseEntity<Session> session(int status, UUID merchantId, String role) {
        String refresh = Ids.base62(48);
        jdbc.sql("DELETE FROM refresh_tokens WHERE expires_at < now()").update();
        jdbc.sql("INSERT INTO refresh_tokens (token_hash, merchant_id, expires_at) "
                + "VALUES (?, ?, now() + make_interval(secs => ?))")
                .params(Hmac.hash(refresh), merchantId, REFRESH_TTL.toSeconds()).update();
        String access = tokens.issue(Tokens.DASHBOARD, merchantId.toString(), Map.of("role", role), ACCESS_TTL);
        return ResponseEntity.status(status)
                .header(HttpHeaders.SET_COOKIE, cookie(refresh, REFRESH_TTL).toString())
                .body(new Session(access, ACCESS_TTL.toSeconds(), role));
    }

    private ResponseCookie cookie(String value, Duration ttl) {
        return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(secureCookies).sameSite("Strict")
                .path("/dashboard/auth").maxAge(ttl).build();
    }
}
