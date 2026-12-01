package dev.chargeflow.web.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * Configuration of {@link TokenAuthFilter}.
 *
 * @param enabled   the filter only enforces anything when true
 * @param scheme    the Authorization scheme ({@code Bearer}; OCPI uses {@code Token})
 * @param base64    when true the credential after the scheme is the base64 of the real token (OCPI 2.2)
 * @param openPaths Ant patterns reachable without a token
 * @param tokens    accepted tokens, stored only as the SHA-256 of the real token
 */
@ConfigurationProperties("chargeflow.auth")
public record TokenAuthProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("Bearer") String scheme,
        @DefaultValue("false") boolean base64,
        @DefaultValue("/actuator/**") List<String> openPaths,
        List<Token> tokens) {

    public enum Role { READ, ADMIN }

    /** @param sha256 lowercase (or uppercase) hex SHA-256 of the real token */
    public record Token(String name, String sha256, Set<Role> roles) {
        boolean isUnset() {
            return (name == null || name.isBlank()) && (sha256 == null || sha256.isBlank())
                    && (roles == null || roles.isEmpty());
        }

        void validate() {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("chargeflow.auth.tokens[].name must not be blank");
            }
            if (sha256 == null || !sha256.matches("[0-9a-fA-F]{64}")) {
                throw new IllegalArgumentException("chargeflow.auth.tokens[" + name
                        + "].sha256 must be the 64-character hex SHA-256 of the token");
            }
            if (roles == null || roles.isEmpty()) {
                throw new IllegalArgumentException("chargeflow.auth.tokens[" + name
                        + "].roles must contain at least one of: read, admin");
            }
        }
    }

    public TokenAuthProperties {
        if (scheme == null || scheme.isBlank()) {
            scheme = "Bearer";
        }
        openPaths = openPaths == null ? List.of() : List.copyOf(openPaths);
        // A service's application.yml may map env placeholders (${AUTH_TOKENS_0_NAME:} ...) onto token
        // slots; slots whose variables are all unset arrive empty and are dropped, half-set ones fail.
        tokens = tokens == null ? List.<Token>of() : tokens.stream().filter(t -> !t.isUnset()).toList();
        tokens.forEach(Token::validate);
        if (enabled && tokens.isEmpty()) {
            throw new IllegalArgumentException(
                    "chargeflow.auth.enabled=true requires at least one entry in chargeflow.auth.tokens");
        }
    }

    /** Lowercase hex SHA-256 of the UTF-8 bytes of {@code token}; use it to produce the configured value. */
    public static String sha256Hex(String token) {
        return HexFormat.of().formatHex(sha256(token.getBytes(StandardCharsets.UTF_8)));
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
