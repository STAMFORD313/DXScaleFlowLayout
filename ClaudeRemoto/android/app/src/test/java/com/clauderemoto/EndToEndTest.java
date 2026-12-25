package com.clauderemoto;

import static org.junit.Assert.*;

import org.junit.Assume;
import org.junit.Test;

import java.util.List;

/** Contra un ClaudeRemoto.exe en marcha: CLAUDEREMOTO_E2E=clauderemoto:ip:puerto/CODIGO */
public class EndToEndTest {
    private static String dump(Screen s) {
        StringBuilder b = new StringBuilder();
        for (List<Screen.Run> l : s.lines) {
            for (Screen.Run r : l) b.append(r.text);
            b.append('\n');
        }
        return b.toString();
    }

    @Test
    public void controlsAnOpenConsole() throws Exception {
        String uri = System.getenv("CLAUDEREMOTO_E2E");
        Assume.assumeNotNull(uri);
        Pairing p = Pairing.fromUri(uri);
        // CLAUDEREMOTO_E2E_RELAY=url del ntfy simulado,url del túnel simulado
        String relay = System.getenv("CLAUDEREMOTO_E2E_RELAY");
        RemoteClient c = relay == null ? new RemoteClient(p) : new RemoteClient(Pairing.of("", p.code)) {
            @Override
            String directory() {
                return relay.split(",")[0];
            }

            @Override
            String tunnelBase(String host) {
                return relay.split(",")[1];
            }
        };
        List<RemoteClient.Session> all = c.sessions();
        assertEquals(1, all.size());
        long id = all.get(0).id;
        Screen s = c.screen(id, "");
        System.out.println(s.title + "\n" + dump(s));
        assertTrue(dump(s).contains("Hola ñ € ╭──╮ normal"));

        c.sendText(id, "¿qué tal?\nlínea 2 \u001b[31m", true);
        for (String k : new String[]{"esc", "arriba", "shift-tab", "ctrl-o"}) {
            c.sendKey(id, k);
            Thread.sleep(150);
        }
        Screen s2 = c.screen(id, s.rev);
        assertNotNull(s2);
        System.out.println(dump(s2));
        assertTrue(dump(s2).contains("línea 2"));

        RemoteClient.RemoteException e = assertThrows(RemoteClient.RemoteException.class, () -> c.sendKey(id, "f13"));
        assertEquals(409, e.status);
        e = assertThrows(RemoteClient.RemoteException.class, () -> c.sendText(4, "x", true));
        assertEquals(410, e.status);
        String code = p.code;
        char last = code.charAt(31), first = code.charAt(0);
        Pairing badToken = Pairing.of(p.hosts.get(0), code.substring(0, 31) + (last == 'A' ? 'B' : 'A'));
        e = assertThrows(RemoteClient.RemoteException.class, () -> new RemoteClient(badToken).sessions());
        assertEquals(401, e.status);
        Pairing badCert = Pairing.of(p.hosts.get(0), (first == 'A' ? 'B' : 'A') + code.substring(1));
        assertThrows(javax.net.ssl.SSLException.class, () -> new RemoteClient(badCert).sessions());

        long t = System.nanoTime();
        assertNull(c.screen(id, c.screen(id, "").rev)); // sin novedades: espera y avisa
        assertTrue(System.nanoTime() - t > 15e9);

        c.sendKey(id, "ctrl-c"); // cierra el programa simulado
        Thread.sleep(1500);
        e = assertThrows(RemoteClient.RemoteException.class, () -> c.sendText(id, "del *", true));
        assertEquals(410, e.status);
        assertTrue(c.sessions().isEmpty());
    }
}
