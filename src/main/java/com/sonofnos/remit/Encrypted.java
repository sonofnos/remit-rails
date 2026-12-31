package com.sonofnos.remit;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/** AES-256-GCM with a fresh nonce per value, so equal account numbers do not look equal. */
@Component
@Converter
class Encrypted implements AttributeConverter<String, String> {
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    Encrypted(@Value("${data.key}") String base64) {
        var bytes = Base64.getDecoder().decode(base64);
        if (bytes.length != 32) throw new IllegalStateException("DATA_KEY must be 32 bytes, base64 encoded");
        key = new SecretKeySpec(bytes, "AES");
    }

    @Override
    public String convertToDatabaseColumn(String plain) {
        var nonce = new byte[12];
        random.nextBytes(nonce);
        var sealed = run(Cipher.ENCRYPT_MODE, nonce, plain.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(ByteBuffer.allocate(12 + sealed.length).put(nonce).put(sealed).array());
    }

    @Override
    public String convertToEntityAttribute(String stored) {
        var all = ByteBuffer.wrap(Base64.getDecoder().decode(stored));
        var nonce = new byte[12];
        all.get(nonce);
        var sealed = new byte[all.remaining()];
        all.get(sealed);
        return new String(run(Cipher.DECRYPT_MODE, nonce, sealed), StandardCharsets.UTF_8);
    }

    private byte[] run(int mode, byte[] nonce, byte[] input) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, nonce));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
