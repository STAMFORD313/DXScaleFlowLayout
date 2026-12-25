package com.clauderemoto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** AES-256-GCM con claves derivadas del código. Debe coincidir con sealed.go. */
final class Crypto {
    static final int NONCE = 12;

    private Crypto() {
    }

    static byte[] key(String token, String purpose) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(("clauderemoto/1/" + purpose + "/" + token).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] seal(String token, String purpose, byte[] plain, byte[] aad) throws GeneralSecurityException {
        byte[] nonce = new byte[NONCE];
        new SecureRandom().nextBytes(nonce);
        byte[] ct = cipher(Cipher.ENCRYPT_MODE, token, purpose, nonce, aad).doFinal(plain);
        byte[] out = Arrays.copyOf(nonce, NONCE + ct.length);
        System.arraycopy(ct, 0, out, NONCE, ct.length);
        return out;
    }

    static byte[] open(String token, String purpose, byte[] box, byte[] aad) throws GeneralSecurityException {
        if (box.length < NONCE) throw new GeneralSecurityException("mensaje incompleto");
        return cipher(Cipher.DECRYPT_MODE, token, purpose, Arrays.copyOf(box, NONCE), aad)
                .doFinal(box, NONCE, box.length - NONCE);
    }

    private static Cipher cipher(int mode, String token, String purpose, byte[] nonce, byte[] aad)
            throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key(token, purpose), "AES"), new GCMParameterSpec(128, nonce));
        c.updateAAD(aad);
        return c;
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(Character.forDigit(x >> 4 & 15, 16)).append(Character.forDigit(x & 15, 16));
        return s.toString();
    }

    static byte[] unhex(String s) {
        if (s.length() % 2 != 0) throw new IllegalArgumentException();
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }
}
