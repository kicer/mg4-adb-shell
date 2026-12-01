package com.kicer.adbshell;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.zip.CRC32;

/**
 * 极简 ADB 客户端：shell 执行 + 文件收发（sync）。
 *
 * 每条命令都新建 socket、完整走一遍 CNXN/AUTH 握手，不复用连接。
 * 复用未完成握手的连接正是很多客户端「第一次连不上」的根源。
 *
 * 协议要点（都在真车机上实测过）：
 *   1. CNXN 必须声明 features，否则裸 shell: 会被 CLSE 拒绝
 *   2. OPEN 的服务名要带 shell: 前缀
 *   3. sync 请求的载荷是逗号分隔文本（SEND 用 "path,mode"）
 *   4. SEND 之后不要等 OKAY，adbd 直接等 DATA
 *   5. 列目录不用 sync LIST（adbd 只返一条 DENT 就关流），改用 shell ls
 */
public class AdbClient {

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;

    private static final int VERSION = 0x01000001;
    private static final int MAX_DATA = 256 * 1024;
    private static final int LOCAL_ID = 1;
    private static final String KEY_FILE = "adbkey.pk8";

    /** 握手时必须在 CNXN 里声明 features，否则 adbd 拒绝裸 shell: 服务。 */
    private static final String CNXN_PAYLOAD = "host::features=shell_v2,cmd\0";

    /** 回调。onData 可能多次，onDone 只一次（error 为 null 表示成功）。 */
    public interface Listener {
        void onData(String text);

        void onDone(String error);
    }

    /** 带进度的回调（文件传输用）。 */
    public interface Progress {
        void onProgress(long done, long total);

        void onDone(String error);
    }

    // ==================== shell ====================

    /** 当前正在用的连接，stopBatch 时直接关掉，让阻塞的 read 立刻抛异常返回。 */
    private static volatile Socket active;

    public static void cancel() {
        Socket s = active;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    public static void exec(Context ctx, String host, int port, String cmd, Listener l) {
        Socket socket = null;
        try {
            socket = connect(ctx, host, port);
            active = socket;
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            int remoteId = openService(in, out, "shell:" + cmd);
            socket.setSoTimeout(120000);
            readShellOutput(in, out, remoteId, l);
            l.onDone(null);
        } catch (SocketTimeoutException e) {
            l.onDone("超时：车机可能弹了授权窗口，点「允许」后重试");
        } catch (Throwable t) {
            l.onDone(describe(t));
        } finally {
            active = null;
            close(socket);
        }
    }

    private static void readShellOutput(InputStream in, OutputStream out, int remoteId, Listener l)
            throws Exception {
        while (true) {
            Msg m = read(in);
            if (m == null) {
                return;
            }
            if (m.cmd == A_WRTE) {
                if (m.data != null && m.data.length > 0) {
                    l.onData(new String(m.data, "UTF-8"));
                }
                write(out, A_OKAY, m.arg0, LOCAL_ID, null);
            } else if (m.cmd == A_CLSE) {
                return;
            }
        }
    }

    // ==================== 列目录 ====================

    /** 一条目录项。 */
    public static final class Entry {
        public String name;
        public boolean dir;
        /** 符号链接：颜色上要和普通目录区分开 */
        public boolean link;
        public long size;
        public String mtime;
    }

    /**
     * 用 shell 的 ls 列目录。sync LIST 在这个 adbd 上不可用（只返一条 DENT 就关流）。
     * 解析 `ls -la --time-style=long-iso` 的输出。
     */
    public static void list(Context ctx, String host, int port, String path, ListResult cb) {
        Socket socket = null;
        try {
            socket = connect(ctx, host, port);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            // toybox ls 不支持 --time-style；路径末尾加 / 才能跟随符号链接（/sdcard 是个链接）
            String p = path.endsWith("/") ? path : path + "/";
            // 结尾的 | cat 不能省：不接管道时 toybox ls 会按终端模式输出，给含空格的文件名
            // 加反斜杠转义（mg4shell (1).apk 变成 mg4shell\ (1).apk），解析出来的名字就是错的。
            String cmd = "ls -la '" + p + "' 2>&1 | cat";
            int remoteId = openService(in, out, "shell:" + cmd);
            socket.setSoTimeout(30000);

            StringBuilder sb = new StringBuilder();
            while (true) {
                Msg m = read(in);
                if (m == null) break;
                if (m.cmd == A_WRTE) {
                    if (m.data != null) {
                        sb.append(new String(m.data, "UTF-8"));
                    }
                    write(out, A_OKAY, m.arg0, LOCAL_ID, null);
                } else if (m.cmd == A_CLSE) {
                    break;
                }
            }
            String text = sb.toString();
            java.util.List<Entry> parsed = parseLs(text, path);
            // ls 的报错和输出混在一起（2>&1），解析不出条目时把原始报错交给界面，
            // 否则目录不存在会显示成一个空目录
            String t = text.trim();
            if (parsed.isEmpty() && t.startsWith("ls:")) {
                cb.onResult(null, t);
                return;
            }
            cb.onResult(parsed, null);
        } catch (Throwable t) {
            cb.onResult(null, describe(t));
        } finally {
            close(socket);
        }
    }

    public interface ListResult {
        void onResult(java.util.List<Entry> entries, String error);
    }

    /**
     * 解析 `ls -la --time-style=long-iso`：
     *   drwxrwx--x 2 root sdcard_rw 4096 2026-11-25 21:00 Download
     */
    private static java.util.List<Entry> parseLs(String text, String base) {
        java.util.List<Entry> out = new java.util.ArrayList<Entry>();
        if (text == null) {
            return out;
        }
        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("total ")) {
                continue;
            }
            // 权限 链接数 属主 属组 大小 日期 时间 名称(可能含空格)
            String[] f = line.split("\\s+", 8);
            if (f.length < 8 || f[0].length() < 10) {
                continue;
            }
            char t = f[0].charAt(0);
            if (t != 'd' && t != '-' && t != 'l') {
                continue;
            }
            Entry e = new Entry();
            // 符号链接（l）也当目录：/sdcard 就是 lrw-r--r-- 指向 /storage/self/primary，
            // 当文件处理的话点它会去下载，直接报错。
            e.link = t == 'l';
            e.dir = t == 'd' || e.link;
            try {
                e.size = Long.parseLong(f[4]);
            } catch (Throwable ignore) {
                e.size = 0;
            }
            e.mtime = f[5] + " " + f[6];
            String name = f[7];
            int arrow = name.indexOf(" -> ");
            if (arrow > 0) {
                name = name.substring(0, arrow);
            }
            e.name = name;
            if (".".equals(name) || "..".equals(name)) {
                continue;
            }
            out.add(e);
        }
        // 目录在前，然后按名字排序
        java.util.Collections.sort(out, new java.util.Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                if (a.dir != b.dir) {
                    return a.dir ? -1 : 1;
                }
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        return out;
    }

    // ==================== 下载（RECV） ====================

    public static void pull(Context ctx, String host, int port, String remote, File local, Progress cb) {
        Socket socket = null;
        FileOutputStream fos = null;
        try {
            socket = connect(ctx, host, port);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            int remoteId = openService(in, out, "sync:");
            socket.setSoTimeout(60000);

            syncRequest(out, remoteId, "RECV", remote);

            fos = new FileOutputStream(local);
            long total = 0;
            ByteArrayOutputStream pending = new ByteArrayOutputStream();
            while (true) {
                Object[] r = syncRead(in, out, pending);
                if (r == null) break;
                String id = (String) r[0];
                byte[] p = (byte[]) r[1];
                if ("DONE".equals(id)) {
                    break;
                }
                if ("FAIL".equals(id)) {
                    cb.onDone("车机拒绝：" + new String(p, "UTF-8"));
                    return;
                }
                if ("DATA".equals(id)) {
                    fos.write(p);
                    total += p.length;
                    cb.onProgress(total, -1);
                }
            }
            fos.close();
            fos = null;
            cb.onProgress(total, total);
            cb.onDone(null);
        } catch (Throwable t) {
            cb.onDone(describe(t));
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignore) {
                }
            }
            close(socket);
        }
    }

    // ==================== 上传（SEND） ====================

    public static void push(Context ctx, String host, int port, File local, String remote, Progress cb) {
        Socket socket = null;
        FileInputStream fis = null;
        try {
            socket = connect(ctx, host, port);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            int remoteId = openService(in, out, "sync:");
            socket.setSoTimeout(60000);

            long total = local.length();
            // SEND 的载荷是 "路径,八进制mode"
            syncRequest(out, remoteId, "SEND", remote + "," + Integer.toOctalString(0644));

            // 注意：这里不等 OKAY。adbd 收到 SEND 后直接等 DATA，
            // 先等 OKAY 会一直阻塞（实测超时）。
            fis = new FileInputStream(local);
            byte[] buf = new byte[64 * 1024];
            int n;
            long sent = 0;
            while ((n = fis.read(buf)) > 0) {
                ByteBuffer b = ByteBuffer.allocate(8 + n).order(ByteOrder.LITTLE_ENDIAN);
                b.put("DATA".getBytes("US-ASCII"));
                b.putInt(n);
                b.put(buf, 0, n);
                write(out, A_WRTE, LOCAL_ID, remoteId, b.array());
                sent += n;
                cb.onProgress(sent, total);
            }
            fis.close();
            fis = null;

            // DONE 带上总长度
            ByteBuffer d = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            d.put("DONE".getBytes("US-ASCII"));
            d.putInt((int) sent);
            write(out, A_WRTE, LOCAL_ID, remoteId, d.array());

            ByteArrayOutputStream pending = new ByteArrayOutputStream();
            Object[] r = syncRead(in, out, pending);
            if (r == null) {
                cb.onDone("没有收到结束确认");
                return;
            }
            if ("OKAY".equals(r[0])) {
                cb.onDone(null);
            } else {
                cb.onDone("车机返回 " + r[0] + ": " + new String((byte[]) r[1], "UTF-8"));
            }
        } catch (Throwable t) {
            cb.onDone(describe(t));
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (Throwable ignore) {
                }
            }
            close(socket);
        }
    }

    // ==================== 握手 ====================

    private static Socket connect(Context ctx, String host, int port) throws Exception {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 4000);
        socket.setSoTimeout(8000);
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();

        write(out, A_CNXN, VERSION, MAX_DATA, CNXN_PAYLOAD.getBytes("UTF-8"));

        boolean sentPublicKey = false;
        for (int i = 0; i < 30; i++) {
            Msg m = read(in);
            if (m == null) {
                throw new Exception("车机在握手阶段断开了连接");
            }
            if (m.cmd == A_CNXN) {
                return socket;
            }
            if (m.cmd == A_AUTH) {
                if (m.arg0 == 1) {
                    write(out, A_AUTH, 2, 0, sign(ctx, m.data));
                } else if (m.arg0 == 3) {
                    if (sentPublicKey) {
                        throw new Exception("需要授权：请到车机屏幕上点「允许」后重试");
                    }
                    write(out, A_AUTH, 3, 0, publicKeyBlob(ctx));
                    sentPublicKey = true;
                }
            } else if (m.cmd == A_CLSE) {
                throw new Exception("adbd 拒绝了连接");
            }
        }
        throw new Exception("握手没有完成");
    }

    /** OPEN 一个服务，返回 remoteId。 */
    private static int openService(InputStream in, OutputStream out, String service) throws Exception {
        write(out, A_OPEN, LOCAL_ID, 0, (service + "\0").getBytes("UTF-8"));
        for (int i = 0; i < 20; i++) {
            Msg m = read(in);
            if (m == null) {
                throw new Exception("打开服务时连接断开");
            }
            if (m.cmd == A_OKAY) {
                return m.arg0;
            }
            if (m.cmd == A_CLSE) {
                throw new Exception("车机拒绝服务 " + service);
            }
        }
        throw new Exception("打开服务超时");
    }

    // ==================== sync 帧 ====================

    /** 发一条 sync 请求：ID(4) + len(4) + payload */
    private static void syncRequest(OutputStream out, int remoteId, String id, String payload)
            throws Exception {
        byte[] p = payload.getBytes("UTF-8");
        ByteBuffer b = ByteBuffer.allocate(8 + p.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put(id.getBytes("US-ASCII"));
        b.putInt(p.length);
        b.put(p);
        write(out, A_WRTE, LOCAL_ID, remoteId, b.array());
    }

    /**
     * 读一条 sync 响应。sync 是连续字节流，必须先缓冲再切分。
     * DATA/OKAY/FAIL/DONE 都是 ID(4)+len(4)+payload。
     */
    private static Object[] syncRead(InputStream in, OutputStream out, ByteArrayOutputStream pending)
            throws Exception {
        while (true) {
            byte[] b = pending.toByteArray();
            if (b.length >= 8) {
                int len = ByteBuffer.wrap(b, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                if (len >= 0 && b.length >= 8 + len) {
                    String id = new String(b, 0, 4, "US-ASCII");
                    byte[] payload = new byte[len];
                    System.arraycopy(b, 8, payload, 0, len);
                    pending.reset();
                    pending.write(b, 8 + len, b.length - 8 - len);
                    return new Object[]{id, payload};
                }
            }
            Msg m = read(in);
            if (m == null) {
                return null;
            }
            if (m.cmd == A_CLSE) {
                return null;
            }
            if (m.cmd != A_WRTE) {
                continue;
            }
            if (m.data != null) {
                pending.write(m.data);
            }
            write(out, A_OKAY, m.arg0, LOCAL_ID, null);
        }
    }

    // ==================== 认证 ====================

    private static PrivateKey privateKey(Context ctx) throws Exception {
        File f = new File(ctx.getFilesDir(), KEY_FILE);
        byte[] encoded;
        if (f.isFile() && f.length() > 0) {
            encoded = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int off = 0;
            while (off < encoded.length) {
                int n = in.read(encoded, off, encoded.length - off);
                if (n < 0) break;
                off += n;
            }
            in.close();
        } else {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            encoded = kpg.generateKeyPair().getPrivate().getEncoded();
            FileOutputStream out = new FileOutputStream(f);
            out.write(encoded);
            out.close();
        }
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(encoded));
    }

    private static byte[] sign(Context ctx, byte[] token) throws Exception {
        Signature sig = Signature.getInstance("SHA1withRSA");
        sig.initSign(privateKey(ctx));
        sig.update(token);
        return sig.sign();
    }

    private static byte[] publicKeyBlob(Context ctx) throws Exception {
        RSAPrivateCrtKey k = (RSAPrivateCrtKey) privateKey(ctx);
        BigInteger n = k.getModulus();
        BigInteger e = k.getPublicExponent();
        int words = 64;
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        int n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32).intValue();
        int[] nw = toLeWords(n, words);
        int[] rr = toLeWords(BigInteger.ONE.shiftLeft(32 * words).mod(n), words);

        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        writeLeU32(bos, words);
        writeLeU32(bos, n0inv);
        for (int w : nw) writeLeU32(bos, w);
        for (int w : rr) writeLeU32(bos, w);
        writeLeU32(bos, e.intValue());

        byte[] b64 = Base64.encode(bos.toByteArray(), Base64.NO_WRAP);
        String tail = " mg4shell\0";
        byte[] out = new byte[b64.length + tail.length()];
        System.arraycopy(b64, 0, out, 0, b64.length);
        System.arraycopy(tail.getBytes("US-ASCII"), 0, out, b64.length, tail.length());
        return out;
    }

    private static int[] toLeWords(BigInteger v, int words) {
        int[] out = new int[words];
        BigInteger mask = BigInteger.valueOf(0xFFFFFFFFL);
        BigInteger cur = v;
        for (int i = 0; i < words; i++) {
            out[i] = cur.and(mask).intValue();
            cur = cur.shiftRight(32);
        }
        return out;
    }

    private static void writeLeU32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    // ==================== adb 帧 ====================

    static final class Msg {
        int cmd, arg0, arg1;
        byte[] data;
    }

    private static void write(OutputStream out, int cmd, int arg0, int arg1, byte[] data)
            throws Exception {
        int len = data == null ? 0 : data.length;
        CRC32 crc = new CRC32();
        if (data != null) {
            crc.update(data);
        }
        ByteBuffer buf = ByteBuffer.allocate(len + 24).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(cmd);
        buf.putInt(arg0);
        buf.putInt(arg1);
        buf.putInt(len);
        buf.putInt((int) crc.getValue());
        buf.putInt(~cmd);
        if (data != null) {
            buf.put(data);
        }
        out.write(buf.array());
        out.flush();
    }

    private static Msg read(InputStream in) throws Exception {
        byte[] head = new byte[24];
        if (!readFully(in, head)) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = buf.getInt();
        m.arg0 = buf.getInt();
        m.arg1 = buf.getInt();
        int len = buf.getInt();
        buf.getInt();
        if ((buf.getInt() ^ m.cmd) != -1) {
            throw new Exception("帧魔数不匹配");
        }
        if (len < 0 || len > 4 * 1024 * 1024) {
            throw new Exception("帧长度异常: " + len);
        }
        if (len > 0) {
            m.data = new byte[len];
            if (!readFully(in, m.data)) {
                return null;
            }
        }
        return m;
    }

    private static boolean readFully(InputStream in, byte[] buf) throws Exception {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n <= 0) {
                return false;
            }
            off += n;
        }
        return true;
    }

    private static void close(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private static String describe(Throwable t) {
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }
    /**
     * 同步执行，返回完整输出（含错误信息）。
     * 只适合在后台线程调用，内部会阻塞到命令结束。
     */
    public static String execSync(Context ctx, String host, int port, String cmd) {
        final StringBuilder sb = new StringBuilder();
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        exec(ctx, host, port, cmd, new Listener() {
            @Override
            public void onData(String text) {
                sb.append(text);
            }

            @Override
            public void onDone(String error) {
                if (error != null) {
                    sb.append("[err] ").append(error);
                }
                latch.countDown();
            }
        });
        try {
            latch.await(60, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
        return sb.toString();
    }

}
