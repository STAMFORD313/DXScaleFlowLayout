package com.clauderemoto;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Contenido de la consola del PC: líneas formadas por tramos de un mismo color. */
final class Screen {
    static final class Run {
        final String text;
        final int attr; // 4 bits bajos: color de texto; 4 altos: fondo

        Run(String text, int attr) {
            this.text = text;
            this.attr = attr;
        }
    }

    final String title;
    final String rev;
    final List<List<Run>> lines = new ArrayList<>();

    private Screen(String title, String rev) {
        this.title = title;
        this.rev = rev;
    }

    static Screen parse(String json) throws JSONException {
        JSONObject o = new JSONObject(json);
        Screen s = new Screen(o.optString("titulo", ""), o.getString("rev"));
        JSONArray lines = o.optJSONArray("lineas");
        for (int i = 0; lines != null && i < lines.length(); i++) {
            JSONArray l = lines.getJSONArray(i);
            List<Run> runs = new ArrayList<>();
            for (int j = 0; j < l.length(); j++) {
                JSONArray r = l.getJSONArray(j);
                runs.add(new Run(r.getString(0), r.getInt(1)));
            }
            s.lines.add(runs);
        }
        return s;
    }

    /**
     * Acorta las rayas y huecos largos de una línea para que quepa en cols
     * columnas. Así los marcos no ocupan varias filas en el móvil.
     */
    static List<Run> fit(List<Run> line, int cols) {
        int excess = -cols;
        for (Run r : line) excess += r.text.length();
        if (excess <= 0) return line;
        List<Run> out = new ArrayList<>();
        for (Run r : line) {
            StringBuilder b = new StringBuilder();
            String t = r.text;
            for (int i = 0, j; i < t.length(); i = j) {
                char c = t.charAt(i);
                for (j = i + 1; j < t.length() && t.charAt(j) == c; ) j++;
                int n = j - i;
                boolean filler = c == ' ' && i > 0 || c >= '\u2500' && c <= '\u259f';
                if (filler && n > 3 && excess > 0) {
                    int cut = Math.min(excess, n - 3);
                    n -= cut;
                    excess -= cut;
                }
                b.append(t, i, i + n);
            }
            out.add(new Run(b.toString(), r.attr));
        }
        return out;
    }
}
