package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Chiffre la clé de dispositif Geofence (dev_…) d'un véhicule avant de l'enregistrer
 * (AES-256-GCM, clé dérivée de GEOFENCE_DEVICE_KEY_SECRET, à défaut de la clé plateforme).
 * Une valeur illisible (secret changé) donne {@code null} : le véhicule est alors réinscrit.
 */
@Slf4j
@Component
public class GeofenceDeviceKeyCipher {

    private static final String PREFIX = "v1:";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public GeofenceDeviceKeyCipher(
            @Value("${application.geofence-platform.device-key-secret:}") String secret,
            @Value("${application.geofence-platform.platform-api-key:}") String platformKey) {
        String material = secret != null && !secret.isBlank() ? secret : platformKey;
        if ((secret == null || secret.isBlank()) && platformKey != null && !platformKey.isBlank()) {
            log.warn("GEOFENCE_DEVICE_KEY_SECRET absent : les clés de dispositif sont chiffrées avec la clé plateforme "
                    + "(une rotation de cette clé obligera à réinscrire les véhicules).");
        }
        this.key = material == null || material.isBlank() ? null : new SecretKeySpec(sha256(material), "AES");
    }

    public String encrypt(String plain) {
        if (key == null) throw new IllegalStateException("Secret de chiffrement Geofence absent.");
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Chiffrement de la clé Geofence impossible.", e);
        }
    }

    /** Clé en clair, ou {@code null} si la valeur ne peut pas être déchiffrée avec le secret actuel. */
    public String decrypt(String stored) {
        if (key == null || stored == null || !stored.startsWith(PREFIX)) return null;
        try {
            byte[] all = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, all, 0, IV_BYTES));
            return new String(c.doFinal(all, IV_BYTES, all.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
