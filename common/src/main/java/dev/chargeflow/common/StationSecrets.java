package dev.chargeflow.common;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Derives station secrets from a shared seed so that no per-station token has to be distributed:
 * {@code secret = base64url(HMAC-SHA256(seed, "station:" + stationId))}. Used by the station
 * simulator (to authenticate) and session-service (to register the matching hash).
 *
 * <p>Neither the seed nor a derived secret ever appears in an exception message.
 */
public final class StationSecrets {

    public static final int MIN_SEED_LENGTH = 32;

    private static final String HMAC = "HmacSHA256";

    /** Returns the 43-character base64url (unpadded) secret for the given station. */
    public static String derive(String seed, String stationId) {
        if (seed == null || seed.length() < MIN_SEED_LENGTH) {
            throw new IllegalArgumentException("station secret seed must be at least " + MIN_SEED_LENGTH + " characters");
        }
        if (stationId == null || stationId.isBlank()) {
            throw new IllegalArgumentException("station id must not be blank");
        }
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(seed.getBytes(StandardCharsets.UTF_8), HMAC));
            byte[] digest = mac.doFinal(("station:" + stationId).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    /** Lower-case hex SHA-256 of the secret, as stored in {@link RedisKeys#STATION_SECRETS}. */
    public static String sha256Hex(String secret) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private StationSecrets() {
    }
}
