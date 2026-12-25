package com.clauderemoto;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Cliente del programa del PC. Todas las llamadas bloquean: usar fuera del hilo principal. */
final class RemoteClient {
    static final class Session {
        final long id;
        final String title;

        Session(long id, String title) {
            this.id = id;
            this.title = title;
        }
    }

    /** El PC respondió, pero con un error. */
    static final class RemoteException extends IOException {
        final int status;

        RemoteException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final Pairing pairing;
    private final SSLSocketFactory tls;
    private volatile String host;

    RemoteClient(Pairing pairing) {
        this.pairing = pairing;
        this.host = pairing.hosts.get(0);
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new Pinned(pairing.fingerprint())}, null);
            tls = ctx.getSocketFactory();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Lista las sesiones, probando todas las direcciones conocidas del PC. */
    List<Session> sessions() throws IOException {
        List<String> order = new ArrayList<>(pairing.hosts);
        order.remove(host);
        order.add(0, host);
        IOException last = null;
        for (String h : order) {
            try {
                JSONArray a = new JSONObject(call(h, "/sesiones", null)).getJSONArray("sesiones");
                host = h;
                List<Session> out = new ArrayList<>();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject s = a.getJSONObject(i);
                    out.add(new Session(s.getLong("id"), s.getString("titulo")));
                }
                return out;
            } catch (RemoteException e) {
                throw e;
            } catch (IOException e) {
                last = e;
            } catch (JSONException e) {
                throw new IOException("Respuesta no válida del PC", e);
            }
        }
        throw last;
    }

    /** Espera hasta que la pantalla cambie respecto a rev. Devuelve null si no hubo cambios. */
    Screen screen(long id, String rev) throws IOException {
        String body = call(host, "/pantalla?id=" + id + "&rev=" + rev, null);
        if (body == null) return null;
        try {
            return Screen.parse(body);
        } catch (JSONException e) {
            throw new IOException("Respuesta no válida del PC", e);
        }
    }

    void sendText(long id, String text, boolean submit) throws IOException {
        send(id, "texto", text, submit);
    }

    void sendKey(long id, String key) throws IOException {
        send(id, "tecla", key, false);
    }

    private void send(long id, String field, String value, boolean submit) throws IOException {
        try {
            call(host, "/entrada?id=" + id, new JSONObject().put(field, value).put("enviar", submit).toString());
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private String call(String h, String path, String body) throws IOException {
        HttpsURLConnection c = (HttpsURLConnection) new URL("https://" + h + path).openConnection();
        c.setSSLSocketFactory(tls);
        // El certificado ya se comprueba por su huella; el nombre no aporta nada.
        c.setHostnameVerifier((name, session) -> true);
        c.setConnectTimeout(4000);
        c.setReadTimeout(35000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Authorization", "Bearer " + pairing.token());
        if (body != null) {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setFixedLengthStreamingMode(b.length); // impide reenvíos automáticos
            try (OutputStream o = c.getOutputStream()) {
                o.write(b);
            }
        }
        int status = c.getResponseCode();
        if (status == 204) return null;
        String text = read(status < 400 ? c.getInputStream() : c.getErrorStream());
        if (status == 200) return text;
        String msg = "Error " + status;
        try {
            msg = new JSONObject(text).getString("error");
        } catch (JSONException ignored) {
        }
        throw new RemoteException(status, msg);
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = i.read(buf)) > 0; ) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Acepta únicamente el certificado del PC emparejado. */
    private static final class Pinned implements X509TrustManager {
        private final byte[] fingerprint;

        Pinned(byte[] fingerprint) {
            this.fingerprint = fingerprint;
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            try {
                byte[] sha = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                if (MessageDigest.isEqual(Arrays.copyOf(sha, fingerprint.length), fingerprint)) return;
            } catch (GeneralSecurityException e) {
                throw new CertificateException(e);
            }
            throw new CertificateException("El certificado no es el del PC emparejado");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException();
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
