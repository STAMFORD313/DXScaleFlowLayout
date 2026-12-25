package com.clauderemoto;

import static org.junit.Assert.*;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class PairingTest {
    private static final String CODE = "AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQT"; // bytes 0..19

    @Test
    public void qrAndManualGiveTheSameData() {
        Pairing a = Pairing.fromUri("clauderemoto:192.168.1.5:8765,100.64.1.2:8765/" + CODE);
        assertEquals(Arrays.asList("192.168.1.5:8765", "100.64.1.2:8765"), a.hosts);
        assertArrayEquals(new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9}, a.fingerprint());
        assertEquals("BIFQYDIOB4IBCEQT", a.token());
        Pairing b = Pairing.of(" 192.168.1.5  100.64.1.2:8765", "aaaq-eaye audaocajbifqydiob4ibceqt");
        assertEquals(a.toUri(), b.toUri());
    }

    @Test
    public void addressIsOptional() {
        assertTrue(Pairing.fromUri("clauderemoto:/" + CODE).hosts.isEmpty());
        assertTrue(Pairing.fromUri(Pairing.of("", CODE).toUri()).hosts.isEmpty());
    }

    @Test
    public void rejectsBadData() {
        for (String s : new String[]{"https://x/" + CODE, "clauderemoto:1.2.3.4/ABC", "clauderemoto:a@b/" + CODE}) {
            assertThrows(s, IllegalArgumentException.class, () -> Pairing.fromUri(s));
        }
    }

    @Test
    public void fitShortensOnlyRules() {
        String rule = new String(new char[118]).replace('\0', '─');
        List<Screen.Run> out = Screen.fit(Arrays.asList(new Screen.Run("╭" + rule + "╮", 7)), 40);
        assertEquals(40, out.get(0).text.length());
        String prose = "una frase larga que no tiene ninguna raya y debe quedarse exactamente igual";
        assertEquals(prose, Screen.fit(Arrays.asList(new Screen.Run(prose, 7)), 20).get(0).text);
    }
}
