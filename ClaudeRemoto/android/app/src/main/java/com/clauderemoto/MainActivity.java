package com.clauderemoto;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int BAR = 0xFF1C1C1C;
    private static final int[] PALETTE = {
            0xFF0C0C0C, 0xFF3B78FF, 0xFF13A10E, 0xFF3A96DD, 0xFFE0444F, 0xFFB4009E, 0xFFC19C00, 0xFFCCCCCC,
            0xFF8A8A8A, 0xFF6C9BFF, 0xFF16C60C, 0xFF61D6D6, 0xFFE74856, 0xFFD670D6, 0xFFF9F1A5, 0xFFF2F2F2};
    private static final String[][] KEYS = {
            {"Esc", "esc"}, {"↑", "arriba"}, {"↓", "abajo"}, {"Intro", "enter"}, {"⇧Tab", "shift-tab"},
            {"Tab", "tab"}, {"Ctrl+C", "ctrl-c"}, {"RePág", "repag"}, {"AvPág", "avpag"}, {"←", "izquierda"},
            {"→", "derecha"}, {"⌫", "borrar"}, {"Ctrl+O", "ctrl-o"}};

    private final ExecutorService sender = Executors.newSingleThreadExecutor(); // conserva el orden de las teclas
    private SharedPreferences prefs;
    private RemoteClient client;
    private long sessionId;
    private Screen current;
    private volatile int generation; // al cambiar, el hilo de lectura anterior se detiene
    private boolean started;

    private TextView title;
    private TextView status;
    private TextView terminal;
    private ScrollView vertical;
    private EditText input;
    private Button send;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("app", MODE_PRIVATE);
        String saved = prefs.getString("pc", null);
        if (saved == null) {
            showPairing();
        } else {
            client = new RemoteClient(Pairing.fromUri(saved));
            showTerminal();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        connect();
    }

    @Override
    protected void onStop() {
        started = false;
        generation++;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        sender.shutdown();
        super.onDestroy();
    }

    // ---- Emparejamiento ----

    private void showPairing() {
        generation++;
        client = null;
        sessionId = 0;
        current = null;
        LinearLayout box = column();
        box.setPadding(dp(24), dp(32), dp(24), dp(24));
        box.addView(label("Conecta con tu PC", 24, Color.WHITE));
        TextView help = label("1. Abre ClaudeRemoto.exe en el PC.\n2. Conecta el móvil a la misma red wifi.\n"
                + "3. Escanea el QR que aparece en el PC.", 16, 0xFFCCCCCC);
        help.setPadding(0, dp(12), 0, dp(20));
        box.addView(help);
        box.addView(button("Escanear QR", v -> new IntentIntegrator(this)
                .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                .setPrompt("Apunta al QR de la pantalla del PC")
                .setBeepEnabled(false)
                .setOrientationLocked(false)
                .initiateScan()));
        TextView or = label("O escribe los datos a mano:", 14, 0xFFAAAAAA);
        or.setPadding(0, dp(28), 0, dp(4));
        box.addView(or);
        EditText host = field("Dirección, p. ej. 192.168.1.20:8765", InputType.TYPE_TEXT_VARIATION_URI);
        EditText code = field("Código", InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.addView(host);
        box.addView(code);
        box.addView(button("Conectar", v -> pair(() -> Pairing.of(host.getText().toString(), code.getText().toString()))));
        ScrollView s = new ScrollView(this);
        s.addView(box);
        setContentView(s);
    }

    private interface PairingSource {
        Pairing get();
    }

    private void pair(PairingSource source) {
        try {
            Pairing p = source.get();
            prefs.edit().putString("pc", p.toUri()).apply();
            client = new RemoteClient(p);
            showTerminal();
            connect();
        } catch (IllegalArgumentException e) {
            toast(e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        IntentResult r = IntentIntegrator.parseActivityResult(request, result, data);
        if (r == null) {
            super.onActivityResult(request, result, data);
        } else if (r.getContents() != null) {
            pair(() -> Pairing.fromUri(r.getContents()));
        }
    }

    // ---- Terminal ----

    private void showTerminal() {
        LinearLayout root = column();

        LinearLayout bar = new LinearLayout(this);
        bar.setBackgroundColor(BAR);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        title = label("Claude Remoto", 16, Color.WHITE);
        title.setSingleLine();
        title.setPadding(dp(14), 0, dp(8), 0);
        title.setOnClickListener(v -> chooseSession());
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(small("A−", "Letra más pequeña", v -> zoom(-1)));
        bar.addView(small("A+", "Letra más grande", v -> zoom(1)));
        bar.addView(small("⋮", "Más opciones", this::showMenu));
        root.addView(bar);

        status = label("", 13, Color.WHITE);
        status.setBackgroundColor(0xFF7A3B1E);
        status.setPadding(dp(14), dp(6), dp(14), dp(6));
        status.setVisibility(View.GONE);
        root.addView(status);

        vertical = new ScrollView(this);
        vertical.setFillViewport(true);
        root.addView(vertical, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        buildTerminal();

        LinearLayout keys = new LinearLayout(this);
        for (String[] k : KEYS) keys.addView(small(k[0], k[0], v -> key(k[1])));
        // Responder a los menús numerados de Claude no necesita Intro.
        for (int i = 1; i <= 4; i++) {
            String n = String.valueOf(i);
            keys.addView(small(n, n, v -> text(n, false, null)), i + 3);
        }
        HorizontalScrollView keyScroll = new HorizontalScrollView(this);
        keyScroll.setHorizontalScrollBarEnabled(false);
        keyScroll.setBackgroundColor(BAR);
        keyScroll.addView(keys);
        root.addView(keyScroll);

        LinearLayout compose = new LinearLayout(this);
        compose.setBackgroundColor(BAR);
        compose.setGravity(Gravity.BOTTOM);
        compose.setPadding(dp(8), 0, dp(8), dp(6));
        input = field("Mensaje para Claude", InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setMaxLines(6);
        compose.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        send = button("Enviar", v -> {
            String t = input.getText().toString();
            if (t.trim().isEmpty()) return;
            send.setEnabled(false);
            text(t, true, () -> {
                if (input.getText().toString().equals(t)) input.setText("");
            });
        });
        compose.addView(send);
        root.addView(compose);
        setContentView(root);
    }

    private void buildTerminal() {
        vertical.removeAllViews();
        terminal = new TextView(this);
        terminal.setTypeface(Typeface.MONOSPACE);
        terminal.setTextColor(PALETTE[7]);
        terminal.setTextSize(TypedValue.COMPLEX_UNIT_SP, prefs.getInt("letra", 12));
        terminal.setTextIsSelectable(true);
        terminal.setPadding(dp(8), dp(8), dp(8), dp(8));
        if (wrap()) {
            vertical.addView(terminal);
        } else {
            HorizontalScrollView h = new HorizontalScrollView(this);
            h.addView(terminal);
            vertical.addView(h);
        }
        render(true);
    }

    private boolean wrap() {
        return prefs.getBoolean("ajustar", true);
    }

    private void render(boolean forceBottom) {
        if (current == null) return;
        View content = vertical.getChildAt(0);
        boolean atBottom = forceBottom
                || content.getHeight() - vertical.getHeight() - vertical.getScrollY() < dp(48);
        // Mientras se selecciona texto para copiar, no se redibuja.
        if (!forceBottom && terminal.hasSelection()) return;
        int width = getResources().getDisplayMetrics().widthPixels - dp(16);
        if (vertical.getWidth() > 0) width = vertical.getWidth() - dp(16);
        // Las rayas pueden venir de otra fuente más ancha que la de las letras.
        float cell = Math.max(terminal.getPaint().measureText("M"), terminal.getPaint().measureText("─"));
        int cols = Math.max(10, (int) (width / cell));
        SpannableStringBuilder b = new SpannableStringBuilder();
        for (List<Screen.Run> line : current.lines) {
            if (b.length() > 0) b.append('\n');
            for (Screen.Run r : wrap() ? Screen.fit(line, cols) : line) {
                int from = b.length();
                b.append(r.text);
                int fg = r.attr & 15, bg = r.attr >> 4 & 15;
                if (fg != 7) span(b, new ForegroundColorSpan(PALETTE[fg]), from);
                if (bg != 0) span(b, new BackgroundColorSpan(PALETTE[bg]), from);
            }
        }
        terminal.setText(b);
        if (atBottom) vertical.post(() -> vertical.scrollTo(0, vertical.getChildAt(0).getHeight()));
    }

    private static void span(SpannableStringBuilder b, Object span, int from) {
        b.setSpan(span, from, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private void zoom(int delta) {
        int size = Math.max(5, Math.min(24, prefs.getInt("letra", 12) + delta));
        prefs.edit().putInt("letra", size).apply();
        terminal.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        render(false);
    }

    private void showMenu(View anchor) {
        PopupMenu m = new PopupMenu(this, anchor);
        m.getMenu().add("Cambiar de sesión").setOnMenuItemClickListener(i -> {
            chooseSession();
            return true;
        });
        m.getMenu().add("Ajustar líneas al ancho").setCheckable(true).setChecked(wrap())
                .setOnMenuItemClickListener(i -> {
                    prefs.edit().putBoolean("ajustar", !wrap()).apply();
                    buildTerminal();
                    return true;
                });
        m.getMenu().add("Conectar con otro PC").setOnMenuItemClickListener(i -> {
            new AlertDialog.Builder(this)
                    .setMessage("Se olvidará el PC actual. Para volver a usarlo tendrás que escanear su QR.")
                    .setPositiveButton("Olvidar", (d, w) -> {
                        prefs.edit().remove("pc").apply();
                        showPairing();
                    })
                    .setNegativeButton("Cancelar", null).show();
            return true;
        });
        m.show();
    }

    // ---- Conexión ----

    /** Busca las sesiones abiertas y empieza a seguir una. */
    private void connect() {
        if (client == null || !started) return;
        int gen = ++generation;
        RemoteClient c = client;
        new Thread(() -> {
            while (gen == generation) {
                try {
                    List<RemoteClient.Session> all = c.sessions();
                    if (all.isEmpty()) {
                        ui(gen, () -> showStatus("No hay ningún Claude Code abierto en el PC. Esperando…"));
                    } else {
                        ui(gen, () -> pick(all));
                        return;
                    }
                } catch (IOException e) {
                    ui(gen, () -> showStatus(explain(e)));
                }
                pause(3000);
            }
        }).start();
    }

    private void pick(List<RemoteClient.Session> all) {
        for (RemoteClient.Session s : all) {
            if (s.id == sessionId) {
                follow(s);
                return;
            }
        }
        if (all.size() == 1) {
            follow(all.get(0));
        } else {
            showChooser(all);
        }
    }

    private void chooseSession() {
        if (client == null) return;
        RemoteClient c = client;
        new Thread(() -> {
            try {
                List<RemoteClient.Session> all = c.sessions();
                runOnUiThread(() -> {
                    if (c != client || isFinishing()) return;
                    if (all.isEmpty()) toast("No hay ningún Claude Code abierto en el PC");
                    else showChooser(all);
                });
            } catch (IOException e) {
                runOnUiThread(() -> toast(explain(e)));
            }
        }).start();
    }

    private void showChooser(List<RemoteClient.Session> all) {
        String[] names = new String[all.size()];
        for (int i = 0; i < names.length; i++) names[i] = all.get(i).title + "  ·  " + all.get(i).id;
        if (sessionId == 0) showStatus("Toca el título para elegir una sesión");
        new AlertDialog.Builder(this).setTitle("Sesiones abiertas")
                .setItems(names, (d, i) -> follow(all.get(i))).show();
    }

    private void follow(RemoteClient.Session s) {
        if (client == null || !started) return;
        if (s.id != sessionId) current = null;
        sessionId = s.id;
        title.setText(s.title);
        int gen = ++generation;
        RemoteClient c = client;
        new Thread(() -> {
            String rev = "";
            while (gen == generation) {
                try {
                    Screen screen = c.screen(s.id, rev);
                    if (screen != null) rev = screen.rev;
                    ui(gen, () -> {
                        status.setVisibility(View.GONE);
                        if (screen == null) return;
                        boolean first = current == null;
                        current = screen;
                        if (!screen.title.trim().isEmpty()) title.setText(screen.title.trim());
                        render(first);
                    });
                } catch (RemoteClient.RemoteException e) {
                    ui(gen, () -> {
                        showStatus(explain(e));
                        if (e.status == 410) sessionId = 0;
                    });
                    pause(2000);
                    ui(gen, this::connect);
                    return;
                } catch (IOException e) {
                    ui(gen, () -> showStatus(explain(e)));
                    pause(2000);
                    ui(gen, this::connect); // puede que el PC tenga ahora otra dirección
                    return;
                }
            }
        }).start();
    }

    private void key(String name) {
        transmit((c, id) -> c.sendKey(id, name), null);
    }

    private void text(String t, boolean submit, Runnable onSent) {
        transmit((c, id) -> c.sendText(id, t, submit), onSent);
    }

    private interface Action {
        void run(RemoteClient c, long id) throws IOException;
    }

    private void transmit(Action a, Runnable onSent) {
        RemoteClient c = client;
        long id = sessionId;
        if (c == null || id == 0) {
            send.setEnabled(true);
            toast("Todavía no hay una sesión conectada");
            return;
        }
        sender.execute(() -> {
            String error = null;
            try {
                a.run(c, id);
            } catch (IOException e) {
                error = "No se pudo confirmar el envío. " + explain(e);
            }
            String err = error;
            runOnUiThread(() -> {
                send.setEnabled(true);
                if (err != null) toast(err);
                else if (onSent != null) onSent.run();
            });
        });
    }

    private static String explain(IOException e) {
        if (e instanceof RemoteClient.RemoteException) {
            return ((RemoteClient.RemoteException) e).status == 401
                    ? "El PC no reconoce el código. Vuelve a escanear el QR." : e.getMessage();
        }
        if (e instanceof javax.net.ssl.SSLException) {
            return "No es el PC emparejado, o su código cambió. Vuelve a escanear el QR.";
        }
        return "Sin conexión con el PC. ¿Está abierto ClaudeRemoto y en la misma red?";
    }

    private void showStatus(String s) {
        status.setText(s);
        status.setVisibility(View.VISIBLE);
    }

    private void ui(int gen, Runnable r) {
        runOnUiThread(() -> {
            if (gen == generation) r.run();
        });
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- Piezas de interfaz ----

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private TextView label(String text, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private EditText field(String hint, int type) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(InputType.TYPE_CLASS_TEXT | type);
        e.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        return e;
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private Button small(String text, String description, View.OnClickListener l) {
        Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
        b.setText(text);
        b.setContentDescription(description);
        b.setAllCaps(false);
        b.setMinWidth(dp(48));
        b.setMinimumWidth(dp(48));
        b.setPadding(dp(10), 0, dp(10), 0);
        b.setOnClickListener(l);
        return b;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
