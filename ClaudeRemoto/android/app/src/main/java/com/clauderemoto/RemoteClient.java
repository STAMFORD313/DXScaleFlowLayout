package com.clauderemoto;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Cliente del programa del PC. Todas las llamadas bloquean: usar fuera del hilo principal. */
class RemoteClient {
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
    private volatile Route route;

    RemoteClient(Pairing pairing) {
        this.pairing = pairing;
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new Pinned(pairing.fingerprint())}, null);
            tls = ctx.getSocketFactory();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Una forma de llegar al PC. body null significa GET; devuelve null si no hay novedades. */
    private interface Route {
        String call(String path, String body) throws IOException;
    }

    /**
     * Lista las sesiones. Prueba a la vez la red local y el túnel por internet,
     * y se queda con lo primero que responda.
     */
    List<Session> sessions() throws IOException {
        List<Callable<Route>> ways = new ArrayList<>();
        for (String h : pairing.hosts) ways.add(() -> (path, body) -> local(h, path, body));
        ways.add(() -> {
            String tunnel = tunnelHost();
            return (path, body) -> sealed(tunnel, path, body);
        });
        ExecutorService pool = Executors.newFixedThreadPool(ways.size());
        try {
            CompletionService<List<Session>> race = new ExecutorCompletionService<>(pool);
            AtomicBoolean won = new AtomicBoolean();
            for (Callable<Route> w : ways) {
                race.submit(() -> {
                    Route r = w.call();
                    List<Session> all = parseSessions(r.call("/sesiones", null));
                    if (won.compareAndSet(false, true)) route = r;
                    return all;
                });
            }
            IOException worst = null;
            for (int i = 0; i < ways.size(); i++) {
                try {
                    return race.take().get();
                } catch (ExecutionException e) {
                    IOException io = e.getCause() instanceof IOException
                            ? (IOException) e.getCause() : new IOException(e.getCause());
                    if (worst == null || rank(io) > rank(worst)) worst = io;
                }
            }
            throw worst;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        } finally {
            pool.shutdownNow();
        }
    }

    /** Si todo falla, se muestra el error que más explica. */
    private static int rank(IOException e) {
        return e instanceof RemoteException ? 2 : e instanceof SSLException ? 1 : 0;
    }

    private static List<Session> parseSessions(String body) throws IOException {
        try {
            JSONArray a = new JSONObject(body).getJSONArray("sesiones");
            List<Session> out = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                JSONObject s = a.getJSONObject(i);
                out.add(new Session(s.getLong("id"), s.getString("titulo")));
            }
            return out;
        } catch (JSONException e) {
            throw new IOException("Respuesta no válida del PC", e);
        }
    }

    private String call(String path, String body) throws IOException {
        Route r = route;
        if (r == null) throw new IOException("Sin conexión");
        return r.call(path, body);
    }

    /** Espera hasta que la pantalla cambie respecto a rev. Devuelve null si no hubo cambios. */
    Screen screen(long id, String rev) throws IOException {
        String body = call("/pantalla?id=" + id + "&rev=" + rev, null);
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
            call("/entrada?id=" + id, new JSONObject().put(field, value).put("enviar", submit).toString());
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    // ---- Red local: TLS con el certificado del PC ----

    private String local(String host, String path, String body) throws IOException {
        HttpsURLConnection c = (HttpsURLConnection) new URL("https://" + host + path).openConnection();
        c.setSSLSocketFactory(tls);
        // El certificado ya se comprueba por su huella; el nombre no aporta nada.
        c.setHostnameVerifier((name, session) -> true);
        c.setRequestProperty("Authorization", "Bearer " + pairing.token());
        int status = exchange(c, body == null ? null : body.getBytes(StandardCharsets.UTF_8));
        return result(status, new String(read(c, status), StandardCharsets.UTF_8));
    }

    // ---- Internet: túnel de Cloudflare con cifrado propio encima ----

    /** Dirección actual del túnel, que el PC deja cifrada en ntfy. */
    private String tunnelHost() throws IOException {
        String topic = "cr" + Crypto.hex(Crypto.key(pairing.token(), "buzon")).substring(0, 40);
        HttpURLConnection c = (HttpURLConnection) new URL(directory() + "/" + topic + "/json?poll=1&since=12h").openConnection();
        int status = exchange(c, null);
        String body = new String(read(c, status), StandardCharsets.UTF_8);
        if (status != 200) throw new IOException("ntfy: " + status);
        String host = null;
        long newest = 0;
        for (String line : body.split("\n")) {
            try {
                JSONObject m = new JSONObject(new String(Crypto.open(pairing.token(), "direccion",
                        Crypto.unhex(new JSONObject(line).getString("message")), new byte[0]), StandardCharsets.UTF_8));
                if (m.getLong("ts") > newest) {
                    newest = m.getLong("ts");
                    host = m.getString("host");
                }
            } catch (JSONException | GeneralSecurityException | IllegalArgumentException ignored) {
                // No es un mensaje de nuestro PC.
            }
        }
        if (host == null || !host.matches("[a-z0-9-]+\\.trycloudflare\\.com")) {
            throw new IOException("El PC no ha publicado su dirección");
        }
        return host;
    }

    private String sealed(String host, String path, String body) throws IOException {
        try {
            String plain = new JSONObject().put("ts", System.currentTimeMillis())
                    .put("metodo", body == null ? "GET" : "POST").put("ruta", path)
                    .put("cuerpo", body == null ? "" : body).toString();
            byte[] box = Crypto.seal(pairing.token(), "peticion", plain.getBytes(StandardCharsets.UTF_8),
                    host.getBytes(StandardCharsets.UTF_8));
            HttpURLConnection c = (HttpURLConnection) new URL(tunnelBase(host) + "/").openConnection();
            int status = exchange(c, box);
            byte[] reply = read(c, status);
            if (status != 200) throw new IOException("Túnel: " + status);
            // La respuesta va ligada a esta petición concreta.
            JSONObject r = new JSONObject(new String(Crypto.open(pairing.token(), "respuesta", reply,
                    Arrays.copyOf(box, Crypto.NONCE)), StandardCharsets.UTF_8));
            return result(r.getInt("estado"), r.getString("cuerpo"));
        } catch (JSONException | GeneralSecurityException e) {
            throw new IOException("Respuesta no válida del túnel", e);
        }
    }

    // Las pruebas los sustituyen por servidores locales.
    String directory() {
        return "https://ntfy.sh";
    }

    String tunnelBase(String host) {
        return "https://" + host;
    }

    // ---- HTTP ----

    private static int exchange(HttpURLConnection c, byte[] body) throws IOException {
        c.setConnectTimeout(6000);
        c.setReadTimeout(35000);
        c.setInstanceFollowRedirects(false);
        c.setUseCaches(false);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setFixedLengthStreamingMode(body.length); // impide reenvíos automáticos
            try (OutputStream o = c.getOutputStream()) {
                o.write(body);
            }
        }
        return c.getResponseCode();
    }

    private static String result(int status, String text) throws RemoteException {
        if (status == 204) return null;
        if (status == 200) return text;
        String msg = "Error " + status;
        try {
            msg = new JSONObject(text).getString("error");
        } catch (JSONException ignored) {
        }
        throw new RemoteException(status, msg);
    }

    private static byte[] read(HttpURLConnection c, int status) throws IOException {
        InputStream in = status < 400 ? c.getInputStream() : c.getErrorStream();
        if (in == null) return new byte[0];
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = i.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toByteArray();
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
