import java.io.*;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.zip.CRC32;

/**
 * 验证 adb sync 协议：LIST / RECV / SEND。
 * 复用 AdbTest 的握手逻辑，OPEN 的服务名换成 "sync:"。
 */
public class SyncTest {

    static final int A_CNXN = 0x4e584e43;
    static final int A_AUTH = 0x48545541;
    static final int A_OPEN = 0x4e45504f;
    static final int A_OKAY = 0x59414b4f;
    static final int A_CLSE = 0x45534c43;
    static final int A_WRTE = 0x45545257;

    static Socket sock;
    static int remoteId = 0;
    static InputStream in;
    static OutputStream out;

    public static void main(String[] a) throws Exception {
        String host = a.length > 0 ? a[0] : "192.168.43.25";
        int port = a.length > 1 ? Integer.parseInt(a[1]) : 5555;
        String mode = a.length > 2 ? a[2] : "list";
        String arg = a.length > 3 ? a[3] : "/sdcard";

        connect(host, port);

        if ("list".equals(mode)) {
            list(arg);
        } else if ("recv".equals(mode)) {
            recv(arg);
        } else if ("send".equals(mode)) {
            send(arg, a.length > 4 ? a[4] : "/sdcard/_sync_test.txt");
        }
        quit();
    }

    // ---------------- 握手 ----------------

    static void connect(String host, int port) throws Exception {
        sock = new Socket();
        sock.connect(new InetSocketAddress(host, port), 5000);
        sock.setSoTimeout(15000);
        in = sock.getInputStream();
        out = sock.getOutputStream();

        adbWrite(out, A_CNXN, 0x01000001, 256 * 1024,
                "host::features=shell_v2,cmd\0".getBytes("UTF-8"));

        for (int i = 0; i < 30; i++) {
            Msg m = adbRead(in);
            if (m == null) throw new IOException("closed during handshake");
            if (m.cmd == A_CNXN) {
                // 打开 sync 服务
                adbWrite(out, A_OPEN, 1, 0, "sync:\0".getBytes("UTF-8"));
                Msg r = adbRead(in);
                if (r == null || r.cmd != A_OKAY) {
                    throw new IOException("sync open failed: " + (r == null ? "null" : name(r.cmd)));
                }
                remoteId = r.arg0;
                System.out.println("sync opened, remoteId=" + remoteId);
                return;
            }
            if (m.cmd == A_AUTH) {
                if (m.arg0 == 1) {
                    adbWrite(out, A_AUTH, 2, 0, sign(m.data));
                } else if (m.arg0 == 3) {
                    adbWrite(out, A_AUTH, 3, 0, pubkeyBlob());
                }
            }
        }
        throw new IOException("handshake failed");
    }

    /** 发一个 sync 请求：ID(4) + len(4 LE) + path */
    static void syncRequest(String id, String path) throws Exception {
        byte[] p = path.getBytes("UTF-8");
        ByteBuffer b = ByteBuffer.allocate(8 + p.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put(id.getBytes("US-ASCII"));
        b.putInt(p.length);
        b.put(p);
        // sync 请求走 adb 的 WRTE 通道
        adbWrite(out, A_WRTE, 1, remoteId, b.array());
    }

    static final ByteArrayOutputStream pending = new ByteArrayOutputStream();

    /**
     * 读一条 sync 响应。sync 是连续字节流，必须先缓冲再切分。
     *
     * 两种帧格式：
     *   DENT  : "DENT" + mode(4) + size(4) + mtime(4) + namelen(4) + name   ← 没有 len！
     *   其它  : ID(4) + len(4) + payload
     */
    static Object[] syncRead() throws Exception {
        while (true) {
            byte[] b = pending.toByteArray();
            if (b.length >= 4) {
                String id = new String(b, 0, 4, "US-ASCII");
                if ("DENT".equals(id)) {
                    if (b.length >= 20) {
                        int nl = ByteBuffer.wrap(b, 16, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                        if (nl >= 0 && b.length >= 20 + nl) {
                            byte[] payload = new byte[16 + nl];
                            System.arraycopy(b, 4, payload, 0, 16 + nl);
                            pending.reset();
                            pending.write(b, 20 + nl, b.length - 20 - nl);
                            return new Object[]{"DENT", payload};
                        }
                    }
                } else if (b.length >= 8) {
                    int len = ByteBuffer.wrap(b, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    if (len >= 0 && b.length >= 8 + len) {
                        byte[] payload = new byte[len];
                        System.arraycopy(b, 8, payload, 0, len);
                        pending.reset();
                        pending.write(b, 8 + len, b.length - 8 - len);
                        return new Object[]{id, payload};
                    }
                }
            }
            Msg m = adbRead(in);
            if (m == null) return null;
            if (m.cmd == A_CLSE) return null;
            if (m.cmd != A_WRTE) continue;
            if (m.data != null) pending.write(m.data);
            adbWrite(out, A_OKAY, m.arg0, 1, null);
        }
    }

    // ---------------- LIST ----------------

    static void list(String path) throws Exception {
        System.out.println("LIST " + path);
        syncRequest("LIST", path);
        while (true) {
            Object[] r = syncRead();
            if (r == null) break;
            String id = (String) r[0];
            byte[] p = (byte[]) r[1];
            if ("DONE".equals(id)) break;
            if ("FAIL".equals(id)) {
                System.out.println("FAIL: " + new String(p, "UTF-8"));
                break;
            }
            if (!"DENT".equals(id) || p.length < 16) continue;
            ByteBuffer b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN);
            int mode = b.getInt();
            int size = b.getInt();
            int mtime = b.getInt();
            int nameLen = b.getInt();
            String nm = new String(p, 16, Math.min(nameLen, p.length - 16), "UTF-8");
            System.out.printf("%s %10d  %s%n", isDir(mode) ? "d" : "-", size, nm);
        }
    }

    static boolean isDir(int mode) {
        return (mode & 0xF000) == 0x4000;
    }

    // ---------------- RECV ----------------

    static void recv(String remote) throws Exception {
        System.out.println("RECV " + remote);
        syncRequest("RECV", remote);
        FileOutputStream fos = new FileOutputStream("/tmp/sync_recv.bin");
        long total = 0;
        while (true) {
            Object[] r = syncRead();
            if (r == null) break;
            String id = (String) r[0];
            byte[] p = (byte[]) r[1];
            if ("DONE".equals(id)) break;
            if ("FAIL".equals(id)) {
                System.out.println("FAIL: " + new String(p, "UTF-8"));
                fos.close();
                return;
            }
            if ("DATA".equals(id)) {
                fos.write(p);
                total += p.length;
            }
        }
        fos.close();
        System.out.println("received " + total + " bytes -> /tmp/sync_recv.bin");
    }

    // ---------------- SEND ----------------

    static void send(String localPath, String remote) throws Exception {
        File f = new File(localPath);
        System.out.println("SEND " + localPath + " -> " + remote + " (" + f.length() + "B)");
        // Android 11 的 sync 请求载荷是逗号分隔文本："path,mode"
        String spec = remote + "," + Integer.toOctalString(0644);
        byte[] p = spec.getBytes("UTF-8");
        ByteBuffer b = ByteBuffer.allocate(8 + p.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("SEND".getBytes("US-ASCII"));
        b.putInt(p.length);
        b.put(p);
        adbWrite(out, A_WRTE, 1, remoteId, b.array());

        // 不等 OKAY，直接推数据（adbd 可能在 SEND 后直接等 DATA）
        System.out.println("(skip OKAY wait, pushing data)");

        // 发数据：DATA + len + bytes
        FileInputStream fis = new FileInputStream(f);
        byte[] buf = new byte[64 * 1024];
        int n;
        long total = 0;
        while ((n = fis.read(buf)) > 0) {
            ByteBuffer db = ByteBuffer.allocate(8 + n).order(ByteOrder.LITTLE_ENDIAN);
            db.put("DATA".getBytes("US-ASCII"));
            db.putInt(n);
            db.put(buf, 0, n);
            adbWrite(out, A_WRTE, 1, remoteId, db.array());
            total += n;
        }
        fis.close();

        // DONE
        ByteBuffer db = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        db.put("DONE".getBytes("US-ASCII"));
        db.putInt((int) total);
        adbWrite(out, A_WRTE, 1, remoteId, db.array());

        Object[] fin = syncRead();
        System.out.println("SEND finished: " + (fin == null ? "null" : fin[0]));
    }

    static void quit() throws Exception {
        try {
            syncRequest("QUIT", "");
        } catch (Throwable ignore) {
        }
        sock.close();
    }

    // ---------------- adb 帧 ----------------

    static class Msg {
        int cmd, arg0, arg1;
        byte[] data;
    }

    static String name(int c) {
        switch (c) {
            case A_CNXN: return "CNXN";
            case A_AUTH: return "AUTH";
            case A_OPEN: return "OPEN";
            case A_OKAY: return "OKAY";
            case A_CLSE: return "CLSE";
            case A_WRTE: return "WRTE";
            default: return String.format("0x%08x", c);
        }
    }

    static void adbWrite(OutputStream o, int cmd, int a0, int a1, byte[] d) throws Exception {
        int len = d == null ? 0 : d.length;
        CRC32 crc = new CRC32();
        if (d != null) crc.update(d);
        ByteBuffer b = ByteBuffer.allocate(len + 24).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(cmd);
        b.putInt(a0);
        b.putInt(a1);
        b.putInt(len);
        b.putInt((int) crc.getValue());
        b.putInt(~cmd);
        if (d != null) b.put(d);
        o.write(b.array());
        o.flush();
    }

    static Msg adbRead(InputStream i) throws Exception {
        byte[] h = new byte[24];
        if (!full(i, h)) return null;
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = b.getInt();
        m.arg0 = b.getInt();
        m.arg1 = b.getInt();
        int len = b.getInt();
        b.getInt();
        if ((b.getInt() ^ m.cmd) != -1) throw new Exception("magic mismatch");
        if (len < 0 || len > 4 * 1024 * 1024) throw new Exception("bad len");
        if (len > 0) {
            m.data = new byte[len];
            if (!full(i, m.data)) return null;
        }
        return m;
    }

    static boolean full(InputStream i, byte[] b) throws Exception {
        int off = 0;
        while (off < b.length) {
            int n = i.read(b, off, b.length - off);
            if (n <= 0) return false;
            off += n;
        }
        return true;
    }

    // ---------------- 认证（复用） ----------------

    static PrivateKey privateKey() throws Exception {
        File f = new File("/tmp/adbtest.key");
        byte[] enc;
        if (f.isFile() && f.length() > 0) {
            enc = new byte[(int) f.length()];
            FileInputStream i = new FileInputStream(f);
            int off = 0;
            while (off < enc.length) {
                int n = i.read(enc, off, enc.length - off);
                if (n < 0) break;
                off += n;
            }
            i.close();
        } else {
            KeyPairGenerator k = KeyPairGenerator.getInstance("RSA");
            k.initialize(2048);
            enc = k.generateKeyPair().getPrivate().getEncoded();
            FileOutputStream o = new FileOutputStream(f);
            o.write(enc);
            o.close();
        }
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(enc));
    }

    static byte[] sign(byte[] token) throws Exception {
        Signature s = Signature.getInstance("SHA1withRSA");
        s.initSign(privateKey());
        s.update(token);
        return s.sign();
    }

    static byte[] pubkeyBlob() throws Exception {
        java.security.interfaces.RSAPrivateCrtKey k =
                (java.security.interfaces.RSAPrivateCrtKey) privateKey();
        BigInteger n = k.getModulus();
        int words = 64;
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        int n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32).intValue();
        int[] nw = words(n, words);
        int[] rr = words(BigInteger.ONE.shiftLeft(32 * words).mod(n), words);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        le32(b, words);
        le32(b, n0inv);
        for (int w : nw) le32(b, w);
        for (int w : rr) le32(b, w);
        le32(b, k.getPublicExponent().intValue());
        String s = Base64.getEncoder().encodeToString(b.toByteArray());
        return (s + " synctest\0").getBytes("US-ASCII");
    }

    static int[] words(BigInteger v, int c) {
        int[] o = new int[c];
        BigInteger m = BigInteger.valueOf(0xFFFFFFFFL);
        BigInteger cur = v;
        for (int i = 0; i < c; i++) {
            o[i] = cur.and(m).intValue();
            cur = cur.shiftRight(32);
        }
        return o;
    }

    static void le32(ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF);
        o.write((v >>> 8) & 0xFF);
        o.write((v >>> 16) & 0xFF);
        o.write((v >>> 24) & 0xFF);
    }
}
