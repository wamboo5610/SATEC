package com.wambgroups.satec.campo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.format.Formatter;
import android.util.JsonWriter;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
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
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPOutputStream;

public class MainActivity extends Activity {
    static final String VERSION = "1.1.0";
    static final String[] MESES = {"Enero", "Febrero", "Marzo", "Abril", "Mayo", "Junio", "Julio", "Agosto",
            "Septiembre", "Octubre", "Noviembre", "Diciembre"};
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
    private ConnectivityManager.NetworkCallback ethCallback, watchCallback;
    private String netAdvice = "";
    private Pending pending;
    private final List<CheckBox> monthChecks = new ArrayList<>();

    /** Lectura del reloj en memoria mientras se eligen los meses. */
    private static class Pending {
        String ip, serial, platform, devName, fw, label, notes;
        int port;
        long t0;
        List<ZkClient.User> users;
        List<ZkClient.Record> records;
        final TreeMap<String, int[]> months = new TreeMap<>(Collections.reverseOrder());
    }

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
        netStatus.setOnClickListener(v -> toastDialog("Conexión con el reloj", netAdvice));
        ipInput.setOnFocusChangeListener((v, has) -> { if (!has) refreshNetwork(); });
        findViewById(R.id.month_all).setOnClickListener(v -> checkMonths(Integer.MAX_VALUE));
        findViewById(R.id.month_last3).setOnClickListener(v -> checkMonths(3));
        findViewById(R.id.month_none).setOnClickListener(v -> checkMonths(0));
        findViewById(R.id.month_save).setOnClickListener(v -> saveMonths());
        findViewById(R.id.month_cancel).setOnClickListener(v -> cancelMonths());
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
    protected void onStart() {
        super.onStart();
        // Pide a Android que mantenga activa la red del adaptador aunque no tenga internet
        // (si no, la apaga y se queda solo con Wi-Fi/datos).
        try {
            ethCallback = netCallback();
            cm.requestNetwork(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(), ethCallback);
        } catch (Exception e) {
            ethCallback = null;
        }
        try {
            watchCallback = netCallback();
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), watchCallback);
        } catch (Exception e) {
            watchCallback = null;
        }
    }

    @Override
    protected void onStop() {
        for (ConnectivityManager.NetworkCallback c : new ConnectivityManager.NetworkCallback[]{ethCallback, watchCallback}) {
            if (c != null) try { cm.unregisterNetworkCallback(c); } catch (Exception ignored) { }
        }
        ethCallback = watchCallback = null;
        super.onStop();
    }

    private ConnectivityManager.NetworkCallback netCallback() {
        return new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { ui.post(MainActivity.this::refreshNetwork); }
            @Override public void onLost(Network n) { ui.post(MainActivity.this::refreshNetwork); }
            @Override public void onLinkPropertiesChanged(Network n, LinkProperties lp) { ui.post(MainActivity.this::refreshNetwork); }
        };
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

    private static boolean sameSubnet(LinkAddress la, String ip) {
        if (la == null || ip == null) return false;
        try {
            byte[] a = la.getAddress().getAddress();
            byte[] b = InetAddress.getByName(ip).getAddress();
            if (b.length != 4) return false;
            int prefix = la.getPrefixLength();
            for (int i = 0; i < 4; i++) {
                int bits = Math.max(0, Math.min(8, prefix - i * 8));
                int mask = bits == 0 ? 0 : (0xFF << (8 - bits)) & 0xFF;
                if ((a[i] & mask) != (b[i] & mask)) return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private String typedClockIp() {
        String ip = ipInput == null ? "" : ipInput.getText().toString().trim();
        return ip.matches("\\d{1,3}(\\.\\d{1,3}){3}") ? ip : null;
    }

    /** Adaptadores USB conectados: nombre y si parecen de red. */
    private List<String[]> usbDevices() {
        List<String[]> out = new ArrayList<>();
        try {
            UsbManager um = getSystemService(UsbManager.class);
            if (um == null) return out;
            for (UsbDevice d : um.getDeviceList().values()) {
                if (d.getDeviceClass() == 9) continue; // hub
                int v = d.getVendorId();
                boolean net = v == 0x0BDA || v == 0x0B95 || v == 0x0424 || v == 0x2001 || v == 0x13B1 || v == 0x17EF
                        || v == 0x2357 || v == 0x0FE6 || v == 0x045E || v == 0x05AC || v == 0x1A86 || v == 0x9710;
                for (int i = 0; i < d.getInterfaceCount(); i++) {
                    UsbInterface it = d.getInterface(i);
                    if (it.getInterfaceClass() == 2 && (it.getInterfaceSubclass() == 6 || it.getInterfaceSubclass() == 13)) net = true;
                }
                String name = d.getProductName();
                if (name == null || name.trim().isEmpty()) name = String.format(Locale.US, "USB %04X:%04X", v, d.getProductId());
                out.add(new String[]{name.trim(), net ? "1" : "0"});
            }
        } catch (Exception ignored) { }
        return out;
    }

    /** Interfaz de red cableada creada por Android (eth0, usb0…), aunque no tenga IP. */
    private String wiredInterface() {
        Set<String> taken = new HashSet<>(); // interfaces de Wi-Fi o datos móviles (en algunos equipos se llaman eth0)
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            LinkProperties lp = cm.getLinkProperties(n);
            if (c != null && lp != null && lp.getInterfaceName() != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                taken.add(lp.getInterfaceName());
            }
        }
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String n = ni.getName();
                if (taken.contains(n)) continue;
                if ((n.startsWith("eth") || n.startsWith("enx") || n.startsWith("usb")) && ni.isUp()) return n;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private void refreshNetwork() {
        Network eth = findNetwork(NetworkCapabilities.TRANSPORT_ETHERNET);
        Network wifi = findNetwork(NetworkCapabilities.TRANSPORT_WIFI);
        LinkAddress e = ipv4(eth), w = ipv4(wifi);
        String clock = typedClockIp();
        String iface = wiredInterface();
        List<String[]> usb = usbDevices();
        String usbNet = null, usbOther = null;
        for (String[] d : usb) {
            if ("1".equals(d[1])) usbNet = d[0];
            else if (usbOther == null) usbOther = d[0];
        }
        String sug = clock != null ? suggestIpFor(clock) : "192.168.0.200";
        String routerHelp = "\n\nSolución segura: un router pequeño (de viaje). Conecta el reloj al router con el cable y el celular a su Wi-Fi "
                + "(o también por cable). Configura el router con una IP de la misma red del reloj (ej. reloj 192.168.0.7 → router 192.168.0.1) "
                + "y con DHCP activo. Si Android avisa «Wi-Fi sin internet», elige mantener la conexión. La app detecta sola por dónde llegar al reloj.";
        StringBuilder sb = new StringBuilder();
        if (e != null) {
            sb.append("● Cable de red conectado · IP ").append(e.getAddress().getHostAddress()).append("/").append(e.getPrefixLength());
            if (clock != null && !sameSubnet(e, clock)) {
                sb.append("\n⚠ El reloj ").append(clock).append(" está en otra red.");
                netAdvice = "El adaptador funciona y recibió la IP " + e.getAddress().getHostAddress() + "/" + e.getPrefixLength()
                        + ", pero el reloj " + clock + " está en otra red.\n\nRevisa la IP del reloj o usa una IP del celular como " + sug + "." + routerHelp;
            } else {
                netAdvice = "Todo listo: el adaptador tiene IP " + e.getAddress().getHostAddress() + ". Pulsa «Probar» para verificar el reloj.";
            }
        } else if (eth != null || iface != null) {
            sb.append("◐ Adaptador conectado").append(iface != null ? " (" + iface + ")" : "").append(", pero sin IP.\nToca aquí para ver cómo resolverlo.");
            netAdvice = "Android sí reconoce el adaptador, pero nadie le asignó una IP: los relojes ZKTeco no reparten IPs (no tienen DHCP), "
                    + "y Android no deja que las apps pongan una IP fija.\n\n"
                    + "Opción 1 — Si tu celular tiene Ajustes → Conexiones / Red → Ethernet (algunos Samsung, Xiaomi o tablets): "
                    + "elige IP estática " + sug + ", máscara 255.255.255.0 (prefijo 24), puerta de enlace vacía o la del reloj."
                    + "\n\nOpción 2 — Conecta el adaptador a un switch o punto de red de la sede que tenga router: el celular recibirá IP de esa red."
                    + routerHelp;
        } else if (usbNet != null) {
            sb.append("◐ Se detecta «").append(usbNet).append("», pero Android no lo activó como red.\nToca aquí para ver qué hacer.");
            netAdvice = "El celular ve el adaptador «" + usbNet + "», pero el sistema no creó la red. Suele pasar cuando el celular no trae "
                    + "controlador para ese chip.\n\n• Desconecta y vuelve a conectar el adaptador con el cable ya puesto al reloj.\n"
                    + "• Reinicia el celular con el adaptador conectado.\n"
                    + "• Prueba otro adaptador: los de chip Realtek RTL8153 o ASIX AX88179 son los más compatibles con Android." + routerHelp;
        } else if (usbOther != null) {
            sb.append("○ Hay un dispositivo USB («").append(usbOther).append("») pero no es un adaptador de red reconocido.\nToca aquí para ver qué hacer.");
            netAdvice = "El celular detecta «" + usbOther + "», pero no parece un adaptador de red, o su parte de red no se activó.\n\n"
                    + "• Si es un hub con varios puertos, conéctalo antes de abrir la app y con el cable de red ya puesto.\n"
                    + "• Prueba un adaptador USB-C a red sencillo (chip Realtek RTL8153 o ASIX AX88179)." + routerHelp;
        } else {
            sb.append("○ No se detecta ningún adaptador. Toca aquí para ver qué revisar.");
            netAdvice = "El celular no ve nada conectado por USB.\n\n"
                    + "• En Xiaomi, Redmi, Poco, Oppo, Realme, Vivo y Honor activa «OTG» en Ajustes (se apaga solo tras unos minutos).\n"
                    + "• Revisa que el conector USB-C entre completo y prueba girarlo.\n"
                    + "• Algunos celulares económicos no admiten adaptadores de red." + routerHelp;
        }
        sb.append("\n").append(w != null ? "● Wi-Fi · IP " + w.getAddress().getHostAddress()
                + (clock != null && sameSubnet(w, clock) ? " · misma red del reloj ✓" : "") : "○ Wi-Fi desconectado");
        netStatus.setText(sb.toString());
    }

    /** Red por la que se llega al reloj: la que esté en su misma subred (cable primero), si no el cable con IP, si no la de por defecto. */
    private Network clockNetwork(String clockIp) {
        Network eth = findNetwork(NetworkCapabilities.TRANSPORT_ETHERNET);
        if (sameSubnet(ipv4(eth), clockIp)) return eth;
        for (Network n : cm.getAllNetworks()) {
            if (sameSubnet(ipv4(n), clockIp)) return n;
        }
        return ipv4(eth) != null ? eth : null;
    }

    private String subnetWarning(String clockIp, Network net) {
        LinkAddress e = ipv4(net);
        if (e == null || sameSubnet(e, clockIp)) return null;
        return "El celular tiene la IP " + e.getAddress().getHostAddress() + "/" + e.getPrefixLength()
                + " y el reloj " + clockIp + ": no están en la misma red. Cambia la IP del cable del celular "
                + "(por ejemplo a " + suggestIpFor(clockIp) + ") o usa un router.";
    }

    private static String suggestIpFor(String clockIp) {
        try {
            return suggestIp(InetAddress.getByName(clockIp).getAddress());
        } catch (Exception e) {
            return "192.168.0.200";
        }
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

        final Network net = clockNetwork(ip);
        String warn = subnetWarning(ip, net);
        busy = true;
        setButtons(false);
        resultCard.setVisibility(View.GONE);
        progressCard.setVisibility(View.VISIBLE);
        findViewById(R.id.month_card).setVisibility(View.GONE);
        progress(download ? "Conectando con el reloj…" : "Probando conexión…", 2, true);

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
                    progress("Ordenando por meses…", 96, false);
                    Pending p = new Pending();
                    p.ip = ip; p.port = port; p.serial = serial; p.platform = platform; p.devName = devName; p.fw = fw;
                    p.label = label; p.notes = notes; p.t0 = t0; p.users = users; p.records = records;
                    Map<String, Set<String>> people = new HashMap<>();
                    for (ZkClient.Record r : records) {
                        String m = r.timestamp.substring(0, 7);
                        int[] c = p.months.get(m);
                        if (c == null) p.months.put(m, c = new int[2]);
                        c[0]++;
                        Set<String> set = people.get(m);
                        if (set == null) people.put(m, set = new HashSet<>());
                        set.add(r.userId);
                    }
                    for (Map.Entry<String, int[]> en : p.months.entrySet()) en.getValue()[1] = people.get(en.getKey()).size();
                    ui.post(() -> showMonths(p));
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

    // ── Elegir meses ────────────────────────────────────────────────────────
    private static String monthName(String ym) {
        int m = Integer.parseInt(ym.substring(5, 7));
        return MESES[m - 1] + " " + ym.substring(0, 4);
    }

    private static String thousands(int n) {
        return String.format(Locale.US, "%,d", n).replace(',', ' ');
    }

    private void showMonths(Pending p) {
        progressCard.setVisibility(View.GONE);
        if (p.records.isEmpty()) {
            pending = p;
            writeSelected(new HashSet<>());
            return;
        }
        pending = p;
        LinearLayout list = findViewById(R.id.month_list);
        list.removeAllViews();
        monthChecks.clear();
        int muted = getColor(R.color.muted);
        for (Map.Entry<String, int[]> en : p.months.entrySet()) {
            CheckBox cb = new CheckBox(this);
            SpannableStringBuilder t = new SpannableStringBuilder(monthName(en.getKey()));
            t.setSpan(new StyleSpan(Typeface.BOLD), 0, t.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            int st = t.length();
            t.append("\n").append(thousands(en.getValue()[0])).append(" marcaciones · ")
                    .append(String.valueOf(en.getValue()[1])).append(" personas");
            t.setSpan(new ForegroundColorSpan(muted), st, t.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            cb.setText(t);
            cb.setTag(en.getKey());
            cb.setTextSize(14);
            cb.setPadding(cb.getPaddingLeft() + 12, 14, 0, 14);
            cb.setOnCheckedChangeListener((b, c) -> updateMonthSummary());
            monthChecks.add(cb);
            list.addView(cb);
        }
        ((TextView) findViewById(R.id.month_info)).setText("Se leyeron " + thousands(p.records.size()) + " marcaciones de "
                + p.months.size() + (p.months.size() == 1 ? " mes" : " meses") + " y " + p.users.size()
                + " empleados. Marca los meses que quieres llevar a SATEC.");
        String saved = prefs.getString("months_pick", "all");
        checkMonths("3".equals(saved) ? 3 : "1".equals(saved) ? 1 : Integer.MAX_VALUE);
        findViewById(R.id.month_card).setVisibility(View.VISIBLE);
        findViewById(R.id.month_card).requestFocus();
        View card = findViewById(R.id.month_card);
        card.post(() -> ((android.widget.ScrollView) findViewById(R.id.root)).smoothScrollTo(0, card.getTop() - 24));
    }

    private void checkMonths(int newest) {
        for (int i = 0; i < monthChecks.size(); i++) monthChecks.get(i).setChecked(i < newest);
        updateMonthSummary();
    }

    private Set<String> selectedMonths() {
        Set<String> sel = new HashSet<>();
        for (CheckBox cb : monthChecks) if (cb.isChecked()) sel.add((String) cb.getTag());
        return sel;
    }

    private void updateMonthSummary() {
        if (pending == null) return;
        int n = 0;
        Set<String> sel = selectedMonths();
        for (String m : sel) n += pending.months.get(m)[0];
        TextView t = findViewById(R.id.month_summary);
        t.setText(sel.isEmpty() ? "Ningún mes elegido" : "Se guardarán " + thousands(n) + " marcaciones de " + sel.size()
                + (sel.size() == 1 ? " mes" : " meses"));
        Button save = findViewById(R.id.month_save);
        save.setEnabled(!sel.isEmpty());
        save.setAlpha(sel.isEmpty() ? .5f : 1f);
    }

    private void saveMonths() {
        Set<String> sel = selectedMonths();
        if (sel.isEmpty() || pending == null) return;
        int total = pending.months.size();
        prefs.edit().putString("months_pick", sel.size() == total ? "all" : sel.size() == 3 ? "3" : sel.size() == 1 ? "1" : "all").apply();
        findViewById(R.id.month_card).setVisibility(View.GONE);
        writeSelected(sel.size() == total ? null : sel);
    }

    private void cancelMonths() {
        new AlertDialog.Builder(this).setMessage("¿Descartar lo leído del reloj? No se guardará ningún archivo.")
                .setPositiveButton("Descartar", (d, w) -> {
                    pending = null;
                    findViewById(R.id.month_card).setVisibility(View.GONE);
                    busy = false;
                    setButtons(true);
                })
                .setNegativeButton("Volver", null).show();
    }

    /** sel == null: todos los meses. */
    private void writeSelected(Set<String> sel) {
        final Pending p = pending;
        progressCard.setVisibility(View.VISIBLE);
        progress("Guardando archivo…", 98, false);
        worker.execute(() -> {
            try {
                List<ZkClient.Record> recs;
                if (sel == null) {
                    recs = p.records;
                } else {
                    recs = new ArrayList<>();
                    for (ZkClient.Record r : p.records) if (sel.contains(r.timestamp.substring(0, 7))) recs.add(r);
                }
                List<String> months = new ArrayList<>(sel == null ? p.months.keySet() : sel);
                Collections.sort(months);
                File f = writePackage(p.ip, p.port, p.serial, p.platform, p.devName, p.fw, p.label, p.notes, p.users, recs,
                        months, p.records.size());
                long secs = (System.currentTimeMillis() - p.t0) / 1000;
                String period = months.isEmpty() ? "Sin marcaciones"
                        : months.size() == 1 ? monthName(months.get(0))
                        : months.size() == p.months.size() && months.size() > 2 ? "Todos los meses (" + monthName(months.get(0)) + " a " + monthName(months.get(months.size() - 1)) + ")"
                        : joinMonths(months);
                final String msg = "Descarga completa ✓\n\n" + period + "\n" + thousands(recs.size()) + " marcaciones · " + p.users.size() + " empleados"
                        + "\nReloj " + nz(p.serial, p.ip) + " · " + secs + " s\nArchivo: " + f.getName()
                        + " (" + Formatter.formatShortFileSize(this, f.length()) + ")";
                ui.post(() -> { pending = null; finish(msg, f); });
            } catch (Exception e) {
                ui.post(() -> {
                    busy = false;
                    setButtons(true);
                    progressCard.setVisibility(View.GONE);
                    toastDialog("No se pudo guardar", String.valueOf(e.getMessage()));
                });
            }
        });
    }

    private static String joinMonths(List<String> months) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < months.size(); i++) {
            if (i > 0) sb.append(i == months.size() - 1 ? " y " : ", ");
            sb.append(monthName(months.get(i)));
        }
        return sb.toString();
    }

    private String friendly(Exception e, String ip, int port, String warn, boolean viaCable) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        StringBuilder sb = new StringBuilder();
        if (warn != null) sb.append(warn).append("\n\n");
        if (m.contains("ECONNREFUSED") || m.contains("refused")) {
            sb.append("El reloj ").append(ip).append(" respondió pero rechazó el puerto ").append(port).append(". Revisa el puerto (normalmente 4370).");
        } else if (m.contains("timed out") || m.contains("timeout") || m.contains("failed to connect") || m.contains("after ")
                || m.contains("EHOSTUNREACH") || m.contains("ENETUNREACH") || m.contains("No route")) {
            sb.append("No hubo respuesta de ").append(ip).append(":").append(port).append(".\n• Revisa la IP del reloj.\n• ")
                    .append(viaCable ? "Verifica que el cable esté bien conectado." : "El celular no tiene una red en la misma subred del reloj (el adaptador no tiene IP), así que intentó por Wi-Fi/datos. Toca el recuadro «Red» para ver cómo resolverlo.")
                    .append("\n• El celular y el reloj deben estar en la misma red.");
        } else {
            sb.append(m);
        }
        return sb.toString();
    }

    private File writePackage(String ip, int port, String serial, String platform, String devName, String fw,
                              String label, String notes, List<ZkClient.User> users, List<ZkClient.Record> records,
                              List<String> months, int totalRead) throws IOException {
        File dir = new File(getFilesDir(), "descargas");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("No se pudo crear la carpeta de descargas");
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String safeSerial = nz(serial, ip).replaceAll("[^A-Za-z0-9._-]", "_");
        String period = months.isEmpty() ? "" : "_" + months.get(0).replace("-", "")
                + (months.size() > 1 ? "-" + months.get(months.size() - 1).replace("-", "") : "");
        File out = new File(dir, "satec_" + safeSerial + period + "_" + stamp + ".satec");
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
                    .name("records_read").value(totalRead)
                    .endObject();
            w.name("months").beginArray();
            for (String m : months) w.value(m);
            w.endArray();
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
                "1. Conecta el adaptador USB-C a red al celular y el cable al reloj. El recuadro «Red» dice si el adaptador se reconoce "
                        + "y si tiene IP; tócalo para ver qué hacer en cada caso.\n"
                        + "2. El celular necesita una IP en la misma red del reloj. Los relojes no reparten IPs: pon IP fija en Ajustes → Ethernet "
                        + "(si tu celular lo tiene) o usa un router pequeño entre el reloj y el celular (cable o Wi-Fi).\n"
                        + "3. Escribe la IP del reloj, pulsa «Probar» y luego «Descargar asistencia». Al terminar de leer, elige los meses que quieres guardar.\n"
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
