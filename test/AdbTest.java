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
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.zip.CRC32;

/**
 * 用和 app 完全相同的协议逻辑连车机 adbd，验证握手/认证/OPEN shell。
 * 桌面版：Base64 用 java.util，key 存文件，无 Android 依赖。
 */
public class AdbTest {

    static final int A_CNXN = 0x4e584e43;
    static final int A_AUTH = 0x48545541;
    static final int A_OPEN = 0x4e45504f;
    static final int A_OKAY = 0x59414b4f;
    static final int A_CLSE = 0x45534c43;
    static final int A_WRTE = 0x45545257;

    public static void main(String[] a) throws Exception {
        String host = a.length > 0 ? a[0] : "192.168.43.25";
        int port = a.length > 1 ? Integer.parseInt(a[1]) : 5555;
        String cmd = a.length > 2 ? a[2] : "id";
        File keyFile = new File("/tmp/adbtest.key");

        if (a.length > 3 && "newkey".equals(a[3])) {
            keyFile.delete();
            System.out.println("== 使用全新 key（模拟 app 首次连接）==");
        } else {
            System.out.println("== 复用已有 key: " + keyFile + " ==");
        }

        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 5000);
        s.setSoTimeout(15000);
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();
        System.out.println("socket connected " + host + ":" + port);

        write(out, A_CNXN, 0x01000001, 256 * 1024, "host::features=shell_v2,cmd,stat_v2,ls_v2\0".getBytes("UTF-8"));

        boolean sentPub = false;
        boolean opened = false;
        for (int i = 0; i < 40 && !opened; i++) {
            Msg m = read(in);
            if (m == null) {
                System.out.println("!! 对端关闭");
                return;
            }
            System.out.println("<- " + name(m.cmd) + " arg0=" + m.arg0
                    + " len=" + (m.data == null ? 0 : m.data.length));
            if (m.cmd == A_CNXN) {
                System.out.println("   banner=" + (m.data == null ? "" : new String(m.data, "UTF-8")));
                String service = cmd.contains(":") ? cmd : ("shell:" + cmd);
                write(out, A_OPEN, 1, 0, (service + "\0").getBytes("UTF-8"));
                System.out.println("-> OPEN " + service);
                opened = true;
            } else if (m.cmd == A_AUTH) {
                if (m.arg0 == 1) {
                    System.out.println("-> AUTH signature");
                    write(out, A_AUTH, 2, 0, sign(keyFile, m.data));
                } else if (m.arg0 == 3) {
                    if (sentPub) {
                        System.out.println("!! adbd 仍在索要公钥：车机上没点「允许」或格式不被接受");
                        return;
                    }
                    System.out.println("-> AUTH RSAPUBLICKEY (mincrypt blob) —— 现在看车机屏幕！");
                    write(out, A_AUTH, 3, 0, pubkeyBlob(keyFile));
                    sentPub = true;
                }
            } else if (m.cmd == A_CLSE) {
                System.out.println("!! CLSE，adbd 拒绝");
                return;
            }
        }
        if (!opened) {
            System.out.println("!! 握手未完成");
            return;
        }

        s.setSoTimeout(30000);
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        while (true) {
            Msg m = read(in);
            if (m == null) {
                break;
            }
            if (m.cmd == A_WRTE) {
                System.out.println("  out<- WRTE arg0=" + m.arg0 + " len=" + (m.data == null ? 0 : m.data.length));
                if (m.data != null) {
                    buf.write(m.data);
                }
                write(out, A_OKAY, m.arg0, 1, null);
            } else if (m.cmd == A_CLSE) {
                System.out.println("  out<- CLSE arg0=" + m.arg0);
                break;
            } else {
                System.out.println("  out<- " + name(m.cmd) + " arg0=" + m.arg0
                        + " arg1=" + m.arg1 + " len=" + (m.data == null ? 0 : m.data.length));
            }
        }
        System.out.println("---- 命令输出 ----");
        System.out.print(new String(buf.toByteArray(), "UTF-8"));
        System.out.println("------------------");
        s.close();
    }

    // ---------------- 认证 ----------------

    static PrivateKey privateKey(File f) throws Exception {
        byte[] enc;
        if (f.isFile() && f.length() > 0) {
            enc = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int off = 0;
            while (off < enc.length) {
                int n = in.read(enc, off, enc.length - off);
                if (n < 0) break;
                off += n;
            }
            in.close();
        } else {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            enc = kpg.generateKeyPair().getPrivate().getEncoded();
            FileOutputStream o = new FileOutputStream(f);
            o.write(enc);
            o.close();
            System.out.println("生成新 key -> " + f);
        }
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(enc));
    }

    static byte[] sign(File f, byte[] token) throws Exception {
        Signature sig = Signature.getInstance("SHA1withRSA");
        sig.initSign(privateKey(f));
        sig.update(token);
        return sig.sign();
    }

    /** Base64(mincrypt blob) + " comment" + \0 */
    static byte[] pubkeyBlob(File f) throws Exception {
        RSAPrivateCrtKey k = (RSAPrivateCrtKey) privateKey(f);
        BigInteger n = k.getModulus();
        BigInteger e = k.getPublicExponent();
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
        le32(b, e.intValue());

        String b64 = Base64.getEncoder().encodeToString(b.toByteArray());
        byte[] tail = " adbtest\0".getBytes("US-ASCII");
        byte[] outb = new byte[b64.length() + tail.length];
        System.arraycopy(b64.getBytes("US-ASCII"), 0, outb, 0, b64.length());
        System.arraycopy(tail, 0, outb, b64.length(), tail.length);
        System.out.println("   blob=" + b.size() + "B base64=" + b64.length() + "B");
        return outb;
    }

    static int[] words(BigInteger v, int count) {
        int[] out = new int[count];
        BigInteger mask = BigInteger.valueOf(0xFFFFFFFFL);
        BigInteger cur = v;
        for (int i = 0; i < count; i++) {
            out[i] = cur.and(mask).intValue();
            cur = cur.shiftRight(32);
        }
        return out;
    }

    static void le32(ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF);
        o.write((v >>> 8) & 0xFF);
        o.write((v >>> 16) & 0xFF);
        o.write((v >>> 24) & 0xFF);
    }

    // ---------------- 帧 ----------------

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

    static void write(OutputStream out, int cmd, int arg0, int arg1, byte[] data) throws Exception {
        int len = data == null ? 0 : data.length;
        CRC32 crc = new CRC32();
        if (data != null) crc.update(data);
        ByteBuffer b = ByteBuffer.allocate(len + 24).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(cmd);
        b.putInt(arg0);
        b.putInt(arg1);
        b.putInt(len);
        b.putInt((int) crc.getValue());
        b.putInt(~cmd);
        if (data != null) b.put(data);
        out.write(b.array());
        out.flush();
    }

    static Msg read(InputStream in) throws Exception {
        byte[] h = new byte[24];
        if (!full(in, h)) return null;
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = b.getInt();
        m.arg0 = b.getInt();
        m.arg1 = b.getInt();
        int len = b.getInt();
        b.getInt();
        if ((b.getInt() ^ m.cmd) != -1) throw new Exception("magic mismatch");
        if (len < 0 || len > 4 * 1024 * 1024) throw new Exception("bad len " + len);
        if (len > 0) {
            m.data = new byte[len];
            if (!full(in, m.data)) return null;
        }
        return m;
    }

    static boolean full(InputStream in, byte[] b) throws Exception {
        int off = 0;
        while (off < b.length) {
            int n = in.read(b, off, b.length - off);
            if (n <= 0) return false;
            off += n;
        }
        return true;
    }
}
