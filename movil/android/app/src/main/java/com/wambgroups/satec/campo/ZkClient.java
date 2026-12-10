package com.wambgroups.satec.campo;

import android.net.Network;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Cliente del protocolo ZKTeco por TCP (puerto 4370).
 * Es el mismo protocolo que usa pyzk en SATEC de escritorio, portado a Java.
 */
public class ZkClient implements Closeable {
    static final int CMD_CONNECT = 1000, CMD_EXIT = 1001, CMD_ENABLEDEVICE = 1002, CMD_DISABLEDEVICE = 1003;
    static final int CMD_AUTH = 1102, CMD_GET_VERSION = 1100, CMD_OPTIONS_RRQ = 11, CMD_GET_FREE_SIZES = 50;
    static final int CMD_USERTEMP_RRQ = 9, CMD_ATTLOG_RRQ = 13;
    static final int CMD_PREPARE_DATA = 1500, CMD_DATA = 1501, CMD_FREE_DATA = 1502;
    static final int CMD_PREPARE_BUFFER = 1503, CMD_READ_BUFFER = 1504;
    static final int CMD_ACK_OK = 2000, CMD_ACK_UNAUTH = 2005;
    static final int FCT_USER = 5;
    static final int USHRT_MAX = 65535;
    static final int MAX_CHUNK = 0xFFC0;

    public interface Progress {
        void onBytes(long done, long total);
    }

    public static class User {
        public int uid;
        public String userId;
        public String name;
        public int privilege;
    }

    public static class Record {
        public String userId;
        public String timestamp;
        public int status;
        public int punch;
    }

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private int session = 0;
    private int replyId = USHRT_MAX - 1;
    private int lastCode;
    private int lastSession;
    private byte[] lastData = new byte[0];
    private boolean connected;

    public int usersCount;
    public int recordsCount;

    public ZkClient(Network network, String ip, int port, int timeoutMs) throws IOException {
        socket = new Socket();
        if (network != null) network.bindSocket(socket);
        socket.setSoTimeout(timeoutMs);
        socket.setTcpNoDelay(true);
        socket.connect(new InetSocketAddress(ip, port), timeoutMs);
        in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 65536));
        out = socket.getOutputStream();
    }

    // ── Conexión ────────────────────────────────────────────────────────────
    public void connect(int password) throws IOException {
        session = 0;
        replyId = USHRT_MAX - 1;
        command(CMD_CONNECT, new byte[0]);
        session = lastSession;
        if (lastCode == CMD_ACK_UNAUTH) {
            command(CMD_AUTH, commKey(password, session));
        }
        if (!isOk(lastCode)) {
            if (lastCode == CMD_ACK_UNAUTH) {
                throw new IOException("Contraseña del reloj incorrecta (clave de comunicación).");
            }
            throw new IOException("El reloj rechazó la conexión (código " + lastCode + ").");
        }
        connected = true;
    }

    public void disable() {
        try { command(CMD_DISABLEDEVICE, new byte[0]); } catch (IOException ignored) { }
    }

    public void enable() {
        try { command(CMD_ENABLEDEVICE, new byte[0]); } catch (IOException ignored) { }
    }

    @Override
    public void close() {
        if (connected) {
            try { command(CMD_EXIT, new byte[0]); } catch (IOException ignored) { }
            connected = false;
        }
        try { socket.close(); } catch (IOException ignored) { }
    }

    // ── Información del equipo ──────────────────────────────────────────────
    public String option(String key) {
        try {
            command(CMD_OPTIONS_RRQ, ("~" + key + "\0").getBytes(StandardCharsets.US_ASCII));
            if (!isOk(lastCode)) return "";
            String s = cString(lastData);
            int eq = s.indexOf('=');
            return (eq >= 0 ? s.substring(eq + 1) : s).replace("=", "").trim();
        } catch (IOException e) {
            return "";
        }
    }

    public String firmware() {
        try {
            command(CMD_GET_VERSION, new byte[0]);
            return isOk(lastCode) ? cString(lastData).trim() : "";
        } catch (IOException e) {
            return "";
        }
    }

    public void readSizes() throws IOException {
        command(CMD_GET_FREE_SIZES, new byte[0]);
        if (!isOk(lastCode)) throw new IOException("El reloj no informó su capacidad.");
        if (lastData.length >= 80) {
            ByteBuffer b = ByteBuffer.wrap(lastData).order(ByteOrder.LITTLE_ENDIAN);
            usersCount = b.getInt(4 * 4);
            recordsCount = b.getInt(8 * 4);
        }
    }

    // ── Empleados ───────────────────────────────────────────────────────────
    public List<User> getUsers(Progress progress) throws IOException {
        readSizes();
        List<User> users = new ArrayList<>();
        if (usersCount == 0) return users;
        byte[] data = readWithBuffer(CMD_USERTEMP_RRQ, FCT_USER, 0, progress);
        if (data.length <= 4) return users;
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int total = b.getInt(0);
        int packet = usersCount > 0 ? total / usersCount : 72;
        int pos = 4;
        if (packet == 28) {
            while (pos + 28 <= data.length) {
                User u = new User();
                u.uid = b.getShort(pos) & 0xFFFF;
                u.privilege = data[pos + 2] & 0xFF;
                u.name = cString(data, pos + 8, 8).trim();
                long uid32 = b.getInt(pos + 24) & 0xFFFFFFFFL;
                u.userId = Long.toString(uid32);
                if (u.name.isEmpty()) u.name = "NN-" + u.userId;
                users.add(u);
                pos += 28;
            }
        } else {
            while (pos + 72 <= data.length) {
                User u = new User();
                u.uid = b.getShort(pos) & 0xFFFF;
                u.privilege = data[pos + 2] & 0xFF;
                u.name = cString(data, pos + 11, 24).trim();
                u.userId = cString(data, pos + 48, 24).trim();
                if (u.name.isEmpty()) u.name = "NN-" + u.userId;
                users.add(u);
                pos += 72;
            }
        }
        return users;
    }

    // ── Marcaciones ─────────────────────────────────────────────────────────
    public List<Record> getAttendance(List<User> users, Progress progress) throws IOException {
        readSizes();
        List<Record> list = new ArrayList<>();
        if (recordsCount == 0) return list;
        byte[] data = readWithBuffer(CMD_ATTLOG_RRQ, 0, 0, progress);
        if (data.length < 4) return list;
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int total = b.getInt(0);
        double recSize = (double) total / recordsCount;
        Map<Integer, String> byUid = new HashMap<>();
        Map<String, Boolean> byUserId = new HashMap<>();
        for (User u : users) {
            byUid.put(u.uid, u.userId);
            byUserId.put(u.userId, true);
        }
        int pos = 4;
        if (recSize == 8) {
            while (pos + 8 <= data.length) {
                int uid = b.getShort(pos) & 0xFFFF;
                Record r = new Record();
                r.status = data[pos + 2] & 0xFF;
                r.timestamp = decodeTime(b.getInt(pos + 3));
                r.punch = data[pos + 7] & 0xFF;
                String uidStr = byUid.get(uid);
                r.userId = uidStr != null ? uidStr : Integer.toString(uid);
                list.add(r);
                pos += 8;
            }
        } else if (recSize == 16) {
            while (pos + 16 <= data.length) {
                long id = b.getInt(pos) & 0xFFFFFFFFL;
                Record r = new Record();
                String userId = Long.toString(id);
                if (!byUserId.containsKey(userId) && byUid.containsKey((int) id)) userId = byUid.get((int) id);
                r.userId = userId;
                r.timestamp = decodeTime(b.getInt(pos + 4));
                r.status = data[pos + 8] & 0xFF;
                r.punch = data[pos + 9] & 0xFF;
                list.add(r);
                pos += 16;
            }
        } else {
            while (pos + 40 <= data.length) {
                Record r = new Record();
                r.userId = cString(data, pos + 2, 24).trim();
                r.status = data[pos + 26] & 0xFF;
                r.timestamp = decodeTime(b.getInt(pos + 27));
                r.punch = data[pos + 31] & 0xFF;
                list.add(r);
                pos += 40;
            }
        }
        return list;
    }

    // ── Lectura por bloques (CMD 1503/1504) ─────────────────────────────────
    private byte[] readWithBuffer(int cmd, int fct, int ext, Progress progress) throws IOException {
        ByteBuffer cs = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN);
        cs.put((byte) 1).putShort((short) cmd).putInt(fct).putInt(ext);
        command(CMD_PREPARE_BUFFER, cs.array());
        if (lastCode == CMD_DATA) {
            if (progress != null) progress.onBytes(lastData.length, lastData.length);
            return lastData;
        }
        if (!isOk(lastCode) || lastData.length < 5) throw new IOException("El reloj no permite la lectura por bloques.");
        int size = ByteBuffer.wrap(lastData, 1, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        ByteArrayOutputStream all = new ByteArrayOutputStream(Math.max(size, 16));
        int start = 0;
        if (progress != null) progress.onBytes(0, size);
        while (start < size) {
            int n = Math.min(MAX_CHUNK, size - start);
            byte[] chunk = readChunk(start, n);
            all.write(chunk, 0, chunk.length);
            start += n;
            if (progress != null) progress.onBytes(start, size);
        }
        try { command(CMD_FREE_DATA, new byte[0]); } catch (IOException ignored) { }
        return all.toByteArray();
    }

    private byte[] readChunk(int start, int size) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                ByteBuffer cs = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(start).putInt(size);
                send(CMD_READ_BUFFER, cs.array());
                Packet p = readPacket();
                if (p.code == CMD_DATA) return p.data;
                if (p.code != CMD_PREPARE_DATA) throw new IOException("Respuesta inesperada del reloj (" + p.code + ")");
                int expected = p.data.length >= 4
                        ? ByteBuffer.wrap(p.data, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() : size;
                ByteArrayOutputStream buf = new ByteArrayOutputStream(expected);
                while (true) {
                    Packet d = readPacket();
                    if (d.code == CMD_DATA) {
                        buf.write(d.data, 0, d.data.length);
                    } else if (d.code == CMD_ACK_OK) {
                        break;
                    } else {
                        throw new IOException("Bloque incompleto (" + d.code + ")");
                    }
                }
                if (buf.size() < expected) throw new IOException("Bloque incompleto");
                return buf.toByteArray();
            } catch (IOException e) {
                last = e;
            }
        }
        throw new IOException("No se pudo leer un bloque de datos: " + (last != null ? last.getMessage() : ""));
    }

    // ── Paquetes ────────────────────────────────────────────────────────────
    private static class Packet {
        int code, session, reply;
        byte[] data;
    }

    private void command(int cmd, byte[] data) throws IOException {
        send(cmd, data);
        Packet p = readPacket();
        lastCode = p.code;
        lastSession = p.session;
        replyId = p.reply;
        lastData = p.data;
    }

    private void send(int cmd, byte[] data) throws IOException {
        ByteBuffer h = ByteBuffer.allocate(8 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        h.putShort((short) cmd).putShort((short) 0).putShort((short) session).putShort((short) replyId).put(data);
        int checksum = checksum(h.array());
        int nextReply = replyId + 1;
        if (nextReply >= USHRT_MAX) nextReply -= USHRT_MAX;
        ByteBuffer pkt = ByteBuffer.allocate(16 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        pkt.putShort((short) 0x5050).putShort((short) 0x7D82).putInt(8 + data.length);
        pkt.putShort((short) cmd).putShort((short) checksum).putShort((short) session).putShort((short) nextReply).put(data);
        out.write(pkt.array());
        out.flush();
    }

    private Packet readPacket() throws IOException {
        byte[] top = new byte[8];
        in.readFully(top);
        ByteBuffer t = ByteBuffer.wrap(top).order(ByteOrder.LITTLE_ENDIAN);
        int m1 = t.getShort(0) & 0xFFFF, m2 = t.getShort(2) & 0xFFFF;
        int len = t.getInt(4);
        if (m1 != 0x5050 || m2 != 0x7D82 || len < 8 || len > 16 * 1024 * 1024) {
            throw new IOException("Paquete inválido: ¿es un reloj ZKTeco en el puerto 4370?");
        }
        byte[] body = new byte[len];
        in.readFully(body);
        ByteBuffer b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        Packet p = new Packet();
        p.code = b.getShort(0) & 0xFFFF;
        p.session = b.getShort(4) & 0xFFFF;
        p.reply = b.getShort(6) & 0xFFFF;
        p.data = new byte[len - 8];
        System.arraycopy(body, 8, p.data, 0, len - 8);
        return p;
    }

    static int checksum(byte[] p) {
        long sum = 0;
        int i = 0;
        int l = p.length;
        while (l > 1) {
            sum += (p[i] & 0xFF) | ((p[i + 1] & 0xFF) << 8);
            if (sum > USHRT_MAX) sum -= USHRT_MAX;
            i += 2;
            l -= 2;
        }
        if (l > 0) sum += p[p.length - 1] & 0xFF;
        while (sum > USHRT_MAX) sum -= USHRT_MAX;
        long c = ~sum;
        while (c < 0) c += USHRT_MAX;
        return (int) (c & 0xFFFF);
    }

    static byte[] commKey(int key, int sessionId) {
        long k = 0;
        for (int i = 0; i < 32; i++) {
            if ((key & (1 << i)) != 0) k = (k << 1) | 1;
            else k = k << 1;
        }
        k = (k + sessionId) & 0xFFFFFFFFL;
        byte[] b = new byte[]{(byte) k, (byte) (k >> 8), (byte) (k >> 16), (byte) (k >> 24)};
        b[0] ^= 'Z';
        b[1] ^= 'K';
        b[2] ^= 'S';
        b[3] ^= 'O';
        byte[] s = new byte[]{b[2], b[3], b[0], b[1]};
        int ticks = 50 & 0xFF;
        return new byte[]{(byte) (s[0] ^ ticks), (byte) (s[1] ^ ticks), (byte) ticks, (byte) (s[3] ^ ticks)};
    }

    static String decodeTime(int raw) {
        long t = raw & 0xFFFFFFFFL;
        long second = t % 60; t /= 60;
        long minute = t % 60; t /= 60;
        long hour = t % 24; t /= 24;
        long day = t % 31 + 1; t /= 31;
        long month = t % 12 + 1; t /= 12;
        long year = t + 2000;
        return String.format(Locale.US, "%04d-%02d-%02d %02d:%02d:%02d", year, month, day, hour, minute, second);
    }

    private static boolean isOk(int code) {
        return code == CMD_ACK_OK || code == CMD_PREPARE_DATA || code == CMD_DATA;
    }

    private static String cString(byte[] data) {
        return cString(data, 0, data.length);
    }

    private static String cString(byte[] data, int off, int len) {
        int end = off;
        int max = Math.min(data.length, off + len);
        while (end < max && data[end] != 0) end++;
        return new String(data, off, end - off, StandardCharsets.UTF_8);
    }
}
