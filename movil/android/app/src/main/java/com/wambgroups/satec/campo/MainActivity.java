package com.wambgroups.satec.campo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.format.Formatter;
import android.util.JsonWriter;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPOutputStream;

public class MainActivity extends Activity {
    static final String VERSION = "1.0.0";
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private ConnectivityManager cm;

    private TextView netStatus, progressText, progressPct, resultText, satecStatus;
    private EditText ipInput, portInput, passInput, labelInput, notesInput, satecUrl, satecCode;
    private ProgressBar progressBar;
    private View progressCard, resultCard;
    private Button downloadBtn, testBtn;
    private LinearLayout filesList;
    private File lastFile;
    private volatile boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("satec", MODE_PRIVATE);
        cm = getSystemService(ConnectivityManager.class);

        View root = findViewById(R.id.root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                top = bars.top;
                bottom = bars.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(v.getPaddingLeft(), top, v.getPaddingRight(), bottom);
            return insets;
        });

        netStatus = findViewById(R.id.net_status);
        ipInput = findViewById(R.id.ip);
        portInput = findViewById(R.id.port);
        passInput = findViewById(R.id.password);
        labelInput = findViewById(R.id.label);
        notesInput = findViewById(R.id.notes);
        progressCard = findViewById(R.id.progress_card);
        progressBar = findViewById(R.id.progress);
        progressText = findViewById(R.id.progress_text);
        progressPct = findViewById(R.id.progress_pct);
        resultCard = findViewById(R.id.result_card);
        resultText = findViewById(R.id.result_text);
        downloadBtn = findViewById(R.id.btn_download);
        testBtn = findViewById(R.id.btn_test);
        satecUrl = findViewById(R.id.satec_url);
        satecCode = findViewById(R.id.satec_code);
        satecStatus = findViewById(R.id.satec_status);
        filesList = findViewById(R.id.files_list);

        ipInput.setText(prefs.getString("ip", ""));
        portInput.setText(prefs.getString("port", "4370"));
        passInput.setText(prefs.getString("pass", "0"));
        labelInput.setText(prefs.getString("label", ""));
        satecUrl.setText(prefs.getString("satec_url", ""));
        satecCode.setText(prefs.getString("satec_code", ""));
        ((TextView) findViewById(R.id.version)).setText("SATEC Campo v" + VERSION + " · Wamb Groups");

        findViewById(R.id.btn_refresh_net).setOnClickListener(v -> refreshNetwork());
        testBtn.setOnClickListener(v -> run(false));
        downloadBtn.setOnClickListener(v -> run(true));
        findViewById(R.id.btn_send).setOnClickListener(v -> { if (lastFile != null) sendToSatec(lastFile); });
        findViewById(R.id.btn_share).setOnClickListener(v -> { if (lastFile != null) share(lastFile); });
        findViewById(R.id.btn_save).setOnClickListener(v -> { if (lastFile != null) saveToDownloads(lastFile); });
        findViewById(R.id.btn_test_satec).setOnClickListener(v -> testSatec());
        findViewById(R.id.btn_help).setOnClickListener(v -> showHelp());

        refreshNetwork();
        refreshFiles();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshNetwork();
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }

    // ── Redes ───────────────────────────────────────────────────────────────
    private Network findNetwork(int transport) {
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null && c.hasTransport(transport)) return n;
        }
        return null;
    }

    private LinkAddress ipv4(Network n) {
        if (n == null) return null;
        LinkProperties lp = cm.getLinkProperties(n);
        if (lp == null) return null;
        for (LinkAddress la : lp.getLinkAddresses()) {
            if (la.getAddress() instanceof Inet4Address) return la;
        }
        return null;
    }

    private void refreshNetwork() {
        Network eth = findNetwork(NetworkCapabilities.TRANSPORT_ETHERNET);
        Network wifi = findNetwork(NetworkCapabilities.TRANSPORT_WIFI);
        LinkAddress e = ipv4(eth), w = ipv4(wifi);
        StringBuilder sb = new StringBuilder();
        if (e != null) {
            sb.append("● Cable de red conectado · IP ").append(e.getAddress().getHostAddress()).append("/").append(e.getPrefixLength());
        } else {
            sb.append("○ Sin cable de red con IP. Conecta el adaptador o usa la misma Wi-Fi del reloj.");
        }
        sb.append("\n").append(w != null ? "● Wi-Fi · IP " + w.getAddress().getHostAddress() : "○ Wi-Fi desconectado");
        netStatus.setText(sb.toString());
    }

    /** Red para hablar con el reloj: el cable si tiene IP, si no la red por defecto. */
    private Network clockNetwork() {
        Network eth = findNetwork(NetworkCapabilities.TRANSPORT_ETHERNET);
        return ipv4(eth) != null ? eth : null;
    }

    private String subnetWarning(String clockIp) {
        LinkAddress e = ipv4(findNetwork(NetworkCapabilities.TRANSPORT_ETHERNET));
        if (e == null) return null;
        try {
            byte[] a = e.getAddress().getAddress();
            byte[] b = InetAddress.getByName(clockIp).getAddress();
            int prefix = e.getPrefixLength();
            for (int i = 0; i < 4; i++) {
                int bits = Math.max(0, Math.min(8, prefix - i * 8));
                int mask = bits == 0 ? 0 : (0xFF << (8 - bits)) & 0xFF;
                if ((a[i] & mask) != (b[i] & mask)) {
                    return "El celular tiene la IP " + e.getAddress().getHostAddress() + "/" + prefix
                            + " y el reloj " + clockIp + ": no están en la misma red. Cambia la IP del cable del celular "
                            + "(por ejemplo a " + suggestIp(b) + ") o usa un router.";
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static String suggestIp(byte[] clock) {
        int last = (clock[3] & 0xFF) == 200 ? 201 : 200;
        return (clock[0] & 0xFF) + "." + (clock[1] & 0xFF) + "." + (clock[2] & 0xFF) + "." + last;
    }

    // ── Descarga ────────────────────────────────────────────────────────────
    private void run(boolean download) {
        if (busy) return;
        final String ip = ipInput.getText().toString().trim();
        if (!ip.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            toastDialog("IP del reloj", "Escribe la IP del reloj, por ejemplo 192.168.0.7. La ves en el reloj: Menú → Comunicación → Red.");
            return;
        }
        final int port = parseInt(portInput.getText().toString(), 4370);
        final int pass = parseInt(passInput.getText().toString(), 0);
        final String label = labelInput.getText().toString().trim();
        final String notes = notesInput.getText().toString().trim();
        prefs.edit().putString("ip", ip).putString("port", String.valueOf(port)).putString("pass", String.valueOf(pass))
                .putString("label", label).apply();

        String warn = subnetWarning(ip);
        busy = true;
        setButtons(false);
        resultCard.setVisibility(View.GONE);
        progressCard.setVisibility(View.VISIBLE);
        progress(download ? "Conectando con el reloj…" : "Probando conexión…", 2, true);
        final Network net = clockNetwork();

        worker.execute(() -> {
            long t0 = System.currentTimeMillis();
            try (ZkClient zk = new ZkClient(net, ip, port, 15000)) {
                zk.connect(pass);
                String serial = zk.option("SerialNumber");
                String platform = zk.option("Platform");
                String devName = zk.option("DeviceName");
                String fw = zk.firmware();
                zk.readSizes();
                final int nUsers = zk.usersCount, nRecords = zk.recordsCount;
                if (!download) {
                    final String msg = "Conexión correcta ✓\n\nReloj: " + nz(devName, "ZKTeco") + "\nSerie: " + nz(serial, "—")
                            + "\nModelo: " + nz(platform, "—") + "\nEmpleados: " + nUsers + "\nMarcaciones: " + nRecords;
                    ui.post(() -> finish(msg, null));
                    return;
                }
                zk.disable();
                try {
                    progress("Leyendo empleados…", 6, false);
                    List<ZkClient.User> users = zk.getUsers((done, total) ->
                            progress("Leyendo empleados…", 6 + (int) (8.0 * done / Math.max(1, total)), false));
                    progress(String.format(Locale.US, "Leyendo %,d marcaciones…", nRecords).replace(',', ' '), 14, false);
                    List<ZkClient.Record> records = zk.getAttendance(users, (done, total) -> {
                        int pct = 14 + (int) (78.0 * done / Math.max(1, total));
                        progress(String.format(Locale.US, "Leyendo marcaciones… %s de %s",
                                Formatter.formatShortFileSize(this, done), Formatter.formatShortFileSize(this, total)), pct, false);
                    });
                    zk.enable();
                    progress("Guardando archivo…", 94, false);
                    File f = writePackage(ip, port, serial, platform, devName, fw, label, notes, users, records);
                    String first = null, last = null;
                    for (ZkClient.Record r : records) {
                        if (first == null || r.timestamp.compareTo(first) < 0) first = r.timestamp;
                        if (last == null || r.timestamp.compareTo(last) > 0) last = r.timestamp;
                    }
                    long secs = (System.currentTimeMillis() - t0) / 1000;
                    final String msg = "Descarga completa ✓\n\n" + users.size() + " empleados · " + records.size() + " marcaciones"
                            + (first != null ? "\nDel " + first.substring(0, 10) + " al " + last.substring(0, 10) : "")
                            + "\nReloj " + nz(serial, ip) + " · " + secs + " s\nArchivo: " + f.getName()
                            + " (" + Formatter.formatShortFileSize(this, f.length()) + ")";
                    ui.post(() -> finish(msg, f));
                } finally {
                    zk.enable();
                }
            } catch (Exception e) {
                final String why = friendly(e, ip, port, warn, net != null);
                ui.post(() -> {
                    busy = false;
                    setButtons(true);
                    progressCard.setVisibility(View.GONE);
                    toastDialog("No se pudo conectar", why);
                });
            }
        });
    }

    private String friendly(Exception e, String ip, int port, String warn, boolean viaCable) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        StringBuilder sb = new StringBuilder();
        if (warn != null) sb.append(warn).append("\n\n");
        if (m.contains("ECONNREFUSED") || m.contains("refused")) {
            sb.append("El reloj ").append(ip).append(" respondió pero rechazó el puerto ").append(port).append(". Revisa el puerto (normalmente 4370).");
        } else if (m.contains("timed out") || m.contains("timeout") || m.contains("EHOSTUNREACH") || m.contains("ENETUNREACH")) {
            sb.append("No hubo respuesta de ").append(ip).append(":").append(port).append(".\n• Revisa la IP del reloj.\n• ")
                    .append(viaCable ? "Verifica que el cable esté bien conectado." : "No se detecta el cable con IP: el celular intentó por Wi-Fi/datos.")
                    .append("\n• El celular y el reloj deben estar en la misma red.");
        } else {
            sb.append(m);
        }
        return sb.toString();
    }

    private File writePackage(String ip, int port, String serial, String platform, String devName, String fw,
                              String label, String notes, List<ZkClient.User> users, List<ZkClient.Record> records) throws IOException {
        File dir = new File(getFilesDir(), "descargas");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("No se pudo crear la carpeta de descargas");
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String safeSerial = nz(serial, ip).replaceAll("[^A-Za-z0-9._-]", "_");
        File out = new File(dir, "satec_" + safeSerial + "_" + stamp + ".satec");
        File tmp = new File(dir, out.getName() + ".part");
        try (JsonWriter w = new JsonWriter(new OutputStreamWriter(new GZIPOutputStream(new FileOutputStream(tmp), 65536), StandardCharsets.UTF_8))) {
            w.beginObject();
            w.name("kind").value("satec-mobile-download");
            w.name("format").value(1);
            w.name("app").value("SATEC Campo");
            w.name("app_version").value(VERSION);
            w.name("downloaded_at").value(new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date()));
            w.name("phone").value(Build.MANUFACTURER + " " + Build.MODEL);
            w.name("label").value(label);
            w.name("notes").value(notes);
            w.name("device").beginObject()
                    .name("ip").value(ip).name("port").value(port).name("serial").value(serial)
                    .name("platform").value(platform).name("name").value(devName).name("firmware").value(fw)
                    .name("users_count").value(users.size()).name("records_count").value(records.size())
                    .endObject();
            w.name("users").beginArray();
            for (ZkClient.User u : users) {
                w.beginObject().name("uid").value(u.uid).name("user_id").value(u.userId)
                        .name("name").value(u.name).name("privilege").value(u.privilege).endObject();
            }
            w.endArray();
            w.name("records").beginArray();
            for (ZkClient.Record r : records) {
                w.beginObject().name("user_id").value(r.userId).name("timestamp").value(r.timestamp)
                        .name("status").value(r.status).name("punch").value(r.punch).endObject();
            }
            w.endArray();
            w.endObject();
        }
        if (!tmp.renameTo(out)) throw new IOException("No se pudo guardar el archivo");
        return out;
    }

    private void finish(String msg, File f) {
        busy = false;
        setButtons(true);
        progressCard.setVisibility(View.GONE);
        resultCard.setVisibility(View.VISIBLE);
        resultText.setText(msg);
        lastFile = f;
        findViewById(R.id.result_actions).setVisibility(f != null ? View.VISIBLE : View.GONE);
        refreshFiles();
    }

    private void progress(String text, int pct, boolean indeterminate) {
        ui.post(() -> {
            progressText.setText(text);
            progressBar.setIndeterminate(indeterminate);
            progressBar.setProgress(pct);
            progressPct.setText(indeterminate ? "" : pct + "%");
        });
    }

    private void setButtons(boolean enabled) {
        downloadBtn.setEnabled(enabled);
        testBtn.setEnabled(enabled);
        downloadBtn.setAlpha(enabled ? 1f : .5f);
        testBtn.setAlpha(enabled ? 1f : .5f);
    }

    // ── Archivos guardados ──────────────────────────────────────────────────
    private File[] savedFiles() {
        File dir = new File(getFilesDir(), "descargas");
        File[] files = dir.listFiles((d, name) -> name.endsWith(".satec"));
        if (files == null) return new File[0];
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return files;
    }

    private void refreshFiles() {
        filesList.removeAllViews();
        File[] files = savedFiles();
        Map<String, Boolean> sent = new HashMap<>();
        for (String s : prefs.getString("sent", "").split("\\|")) if (!s.isEmpty()) sent.put(s, true);
        if (files.length == 0) {
            TextView t = new TextView(this);
            t.setText("Aún no hay descargas.");
            t.setTextColor(getColor(R.color.muted));
            filesList.addView(t);
            return;
        }
        for (File f : files) {
            View row = getLayoutInflater().inflate(R.layout.row_file, filesList, false);
            ((TextView) row.findViewById(R.id.file_name)).setText(f.getName().replace(".satec", ""));
            String when = new SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.US).format(new Date(f.lastModified()));
            ((TextView) row.findViewById(R.id.file_meta)).setText(when + " · " + Formatter.formatShortFileSize(this, f.length())
                    + (sent.containsKey(f.getName()) ? " · Enviado ✓" : ""));
            row.setOnClickListener(v -> fileMenu(f));
            filesList.addView(row);
        }
    }

    private void fileMenu(File f) {
        String[] options = {"Enviar a SATEC por Wi-Fi", "Compartir (WhatsApp, correo, USB…)", "Guardar en Descargas", "Eliminar"};
        new AlertDialog.Builder(this)
                .setTitle(f.getName())
                .setItems(options, (d, which) -> {
                    if (which == 0) sendToSatec(f);
                    else if (which == 1) share(f);
                    else if (which == 2) saveToDownloads(f);
                    else new AlertDialog.Builder(this).setMessage("¿Eliminar esta descarga del celular?")
                                .setPositiveButton("Eliminar", (x, y) -> { f.delete(); refreshFiles(); })
                                .setNegativeButton("Cancelar", null).show();
                })
                .show();
    }

    private void share(File f) {
        Uri uri = Uri.parse("content://" + FilesProvider.AUTHORITY + "/" + Uri.encode(f.getName()));
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("application/octet-stream");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.putExtra(Intent.EXTRA_SUBJECT, "Asistencia " + f.getName());
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(send, "Enviar descarga"));
    }

    private void saveToDownloads(File f) {
        if (Build.VERSION.SDK_INT < 29) {
            toastDialog("Guardar", "En esta versión de Android usa «Compartir» para copiar el archivo.");
            return;
        }
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, f.getName());
            v.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
            v.put(MediaStore.Downloads.RELATIVE_PATH, "Download/SATEC");
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("Sin acceso a Descargas");
            try (OutputStream os = getContentResolver().openOutputStream(uri); InputStream is = new FileInputStream(f)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
            toastDialog("Guardado", "Quedó en Descargas/SATEC/" + f.getName()
                    + "\n\nConecta el celular a la PC por USB y súbelo en SATEC → Más opciones → Descarga desde celular.");
        } catch (Exception e) {
            toastDialog("No se pudo guardar", String.valueOf(e.getMessage()));
        }
    }

    // ── Envío a SATEC por Wi-Fi ─────────────────────────────────────────────
    private String satecBase() {
        String url = satecUrl.getText().toString().trim();
        if (url.isEmpty()) return null;
        if (!url.startsWith("http")) url = "http://" + url;
        if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (!url.matches("https?://[^/]+(:\\d+)?") && !url.matches("https?://[^/]+(:\\d+)?/.*")) return null;
        if (!url.substring(url.indexOf("//") + 2).contains(":")) url = url + ":8000";
        return url;
    }

    private HttpURLConnection open(String url) throws IOException {
        Network wifi = findNetwork(NetworkCapabilities.TRANSPORT_WIFI);
        URL u = new URL(url);
        HttpURLConnection c = (HttpURLConnection) (wifi != null ? wifi.openConnection(u) : u.openConnection());
        c.setConnectTimeout(8000);
        c.setReadTimeout(120000);
        return c;
    }

    private void testSatec() {
        String base = satecBase();
        if (base == null) {
            toastDialog("Dirección de SATEC", "Escribe la dirección que muestra SATEC en la PC (Más opciones → Descarga desde celular), por ejemplo 192.168.1.10:8000");
            return;
        }
        prefs.edit().putString("satec_url", satecUrl.getText().toString().trim()).putString("satec_code", satecCode.getText().toString().trim()).apply();
        satecStatus.setText("Probando…");
        worker.execute(() -> {
            String msg;
            try {
                HttpURLConnection c = open(base + "/api/mobile/hello");
                int code = c.getResponseCode();
                String body = read(c);
                msg = code == 200 && body.contains("satec-mobile-download")
                        ? "● Conectado con SATEC" : "Respondió, pero no parece SATEC (" + code + ")";
            } catch (Exception e) {
                msg = "○ No se pudo conectar: revisa que el celular esté en la misma Wi-Fi que la PC y que SATEC esté abierto.";
            }
            final String m = msg;
            ui.post(() -> satecStatus.setText(m));
        });
    }

    private void sendToSatec(File f) {
        String base = satecBase();
        String code = satecCode.getText().toString().trim();
        if (base == null || code.length() != 6) {
            toastDialog("Conexión con SATEC", "Completa abajo la dirección de SATEC y el código de 6 dígitos que muestra la PC en Más opciones → Descarga desde celular.");
            findViewById(R.id.satec_card).requestFocus();
            return;
        }
        prefs.edit().putString("satec_url", satecUrl.getText().toString().trim()).putString("satec_code", code).apply();
        AlertDialog wait = new AlertDialog.Builder(this).setMessage("Enviando " + f.getName() + "…").setCancelable(false).show();
        worker.execute(() -> {
            String title, msg;
            try {
                HttpURLConnection c = open(base + "/api/mobile/push");
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/octet-stream");
                c.setRequestProperty("X-SATEC-Code", code);
                c.setFixedLengthStreamingMode(f.length());
                try (OutputStream os = c.getOutputStream(); InputStream is = new FileInputStream(f)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                }
                int status = c.getResponseCode();
                String body = read(c);
                if (status == 200) {
                    title = "Enviado ✓";
                    msg = "SATEC recibió la descarga. En la PC, abre Más opciones → Descarga desde celular y pulsa «Guardar en el sistema».";
                    String sent = prefs.getString("sent", "");
                    prefs.edit().putString("sent", sent + "|" + f.getName()).apply();
                } else {
                    title = "SATEC no aceptó el archivo";
                    msg = detail(body, status);
                }
            } catch (Exception e) {
                title = "No se pudo enviar";
                msg = "Revisa que el celular esté en la misma Wi-Fi que la PC y que SATEC esté abierto.\n\n" + e.getMessage();
            }
            final String t = title, m = msg;
            ui.post(() -> {
                wait.dismiss();
                toastDialog(t, m);
                refreshFiles();
            });
        });
    }

    private static String read(HttpURLConnection c) {
        try {
            InputStream is = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
            if (is == null) return "";
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            return sb.toString();
        } catch (IOException e) {
            return "";
        }
    }

    private static String detail(String body, int status) {
        int i = body.indexOf("\"detail\":\"");
        if (i >= 0) {
            int j = body.indexOf('"', i + 10);
            if (j > i) return body.substring(i + 10, j);
        }
        return "Error " + status;
    }

    // ── Utilidades ──────────────────────────────────────────────────────────
    private void showHelp() {
        toastDialog("Cómo usar SATEC Campo",
                "1. Conecta el adaptador USB-red al celular y el cable al reloj.\n"
                        + "2. El celular necesita una IP en la misma red del reloj. Si el reloj es 192.168.0.7, pon en el celular "
                        + "Ajustes → Conexiones → Ethernet → IP fija 192.168.0.200, máscara 255.255.255.0. Si tu celular no tiene esa opción, "
                        + "conecta reloj y celular a un router pequeño.\n"
                        + "3. Escribe la IP del reloj, pulsa «Probar» y luego «Descargar asistencia».\n"
                        + "4. Al volver, envía el archivo a SATEC por Wi-Fi o pásalo a la PC (USB, WhatsApp o correo) y súbelo en "
                        + "Más opciones → Descarga desde celular.\n\n"
                        + "La app solo lee: no borra nada del reloj.");
    }

    private void toastDialog(String title, String msg) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(msg).setPositiveButton("Entendido", null).show();
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static String nz(String s, String def) {
        return s == null || s.trim().isEmpty() ? def : s.trim();
    }
}
