package com.clauderemoto;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Datos para llegar al PC: direcciones y código (huella del certificado + clave). */
final class Pairing {
    static final int DEFAULT_PORT = 8765;
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    final List<String> hosts;
    final String code;

    private Pairing(List<String> hosts, String code) {
        this.hosts = hosts;
        this.code = code;
    }

    /** Lee el contenido del QR: clauderemoto:ip:puerto,ip:puerto/CODIGO */
    static Pairing fromUri(String s) {
        int slash = s.lastIndexOf('/');
        if (!s.startsWith("clauderemoto:") || slash < 0) {
            throw new IllegalArgumentException("Ese QR no es de ClaudeRemoto");
        }
        return of(s.substring("clauderemoto:".length(), slash), s.substring(slash + 1));
    }

    static Pairing of(String addresses, String code) {
        String c = code.toUpperCase(Locale.ROOT).replaceAll("[\\s-]", "");
        if (!c.matches("[A-Z2-7]{32}")) {
            throw new IllegalArgumentException("El código debe tener 32 letras y números (del 2 al 7)");
        }
        List<String> hosts = new ArrayList<>();
        for (String h : addresses.trim().split("[\\s,]+")) {
            if (h.isEmpty()) continue;
            if (!h.matches("[A-Za-z0-9.-]+(:\\d{1,5})?")) {
                throw new IllegalArgumentException("Dirección no válida: " + h);
            }
            hosts.add(h.contains(":") ? h : h + ":" + DEFAULT_PORT);
        }
        if (hosts.isEmpty()) throw new IllegalArgumentException("Falta la dirección del PC");
        return new Pairing(hosts, c);
    }

    String toUri() {
        return "clauderemoto:" + String.join(",", hosts) + "/" + code;
    }

    String token() {
        return code.substring(16);
    }

    /** Primeros 10 bytes del SHA-256 del certificado del PC. */
    byte[] fingerprint() {
        byte[] out = new byte[10];
        int bits = 0, n = 0, o = 0;
        for (int i = 0; i < 16; i++) {
            bits = bits << 5 | ALPHABET.indexOf(code.charAt(i));
            n += 5;
            if (n >= 8) {
                n -= 8;
                out[o++] = (byte) (bits >> n);
                bits &= (1 << n) - 1;
            }
        }
        return out;
    }
}
