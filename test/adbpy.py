#!/usr/bin/env python3
"""用与 app 相同的 adb 协议连车机，跑一条 shell 命令并打印原始输出。
用途：排查 AdbClient.exec 的行为，不依赖 Android 运行时。
用法：python3 adbpy.py "<shell 命令>"
"""
import socket, struct, zlib, sys, os, base64
from cryptography.hazmat.primitives.asymmetric import rsa, padding
from cryptography.hazmat.primitives import hashes, serialization

A_CNXN, A_AUTH, A_OPEN = 0x4e584e43, 0x48545541, 0x4e45504f
A_OKAY, A_CLSE, A_WRTE = 0x59414b4f, 0x45534c43, 0x45545257
NAMES = {A_CNXN: 'CNXN', A_AUTH: 'AUTH', A_OPEN: 'OPEN',
         A_OKAY: 'OKAY', A_CLSE: 'CLSE', A_WRTE: 'WRTE'}
KEY = '/tmp/adbpy.pem'


def load_key():
    if os.path.exists(KEY):
        return serialization.load_pem_private_key(open(KEY, 'rb').read(), None)
    k = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    open(KEY, 'wb').write(k.private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption()))
    return k


def pubkey_blob(k):
    """mincrypt RSAPublicKey 结构，和 AdbClient 一致"""
    pn = k.public_key().public_numbers()
    n, e = pn.n, pn.e
    words = (n.bit_length() + 31) // 32
    n0inv = (1 << 32) - pow(n % (1 << 32), -1, 1 << 32)
    nw = [(n >> (32 * i)) & 0xFFFFFFFF for i in range(words)]
    rr = pow(2, 32 * words, n)
    rw = [(rr >> (32 * i)) & 0xFFFFFFFF for i in range(words)]
    b = struct.pack('<II', words, n0inv & 0xFFFFFFFF)
    b += struct.pack('<%dI' % words, *nw)
    b += struct.pack('<%dI' % words, *rw)
    b += struct.pack('<I', e)
    return base64.b64encode(b) + b' adbpy\0'


def send(out, cmd, a0, a1, data=b''):
    crc = zlib.crc32(data) & 0xFFFFFFFF
    out.sendall(struct.pack('<6I', cmd, a0, a1, len(data), crc, (~cmd) & 0xFFFFFFFF) + data)


def recv(s):
    h = b''
    while len(h) < 24:
        c = s.recv(24 - len(h))
        if not c:
            return None
        h += c
    cmd, a0, a1, ln, crc, mag = struct.unpack('<6I', h)
    data = b''
    while len(data) < ln:
        c = s.recv(ln - len(data))
        if not c:
            return None
        data += c
    return cmd, a0, a1, data


def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else 'id'
    host = sys.argv[2] if len(sys.argv) > 2 else '192.168.43.25'
    port = int(sys.argv[3]) if len(sys.argv) > 3 else 5555
    k = load_key()
    s = socket.create_connection((host, port), timeout=8)
    s.settimeout(30)
    send(s, A_CNXN, 0x01000001, 256 * 1024, b'host::features=shell_v2,cmd\0')
    sent_pub = False
    while True:
        m = recv(s)
        if not m:
            print('!! 对端关闭'); return
        c, a0, a1, d = m
        print('<- %s arg0=%d len=%d' % (NAMES.get(c, hex(c)), a0, len(d)))
        if c == A_CNXN:
            svc = cmd if ':' in cmd else 'shell:' + cmd
            send(s, A_OPEN, 1, 0, svc.encode() + b'\0')
            print('-> OPEN %s' % svc)
            break
        if c == A_AUTH:
            if a0 == 1:
                sig = k.sign(d, padding.PKCS1v15(), hashes.SHA1())
                send(s, A_AUTH, 2, 0, sig)
            elif a0 == 3:
                if sent_pub:
                    print('!! adbd 仍索要公钥'); return
                send(s, A_AUTH, 3, 0, pubkey_blob(k))
                sent_pub = True
        if c == A_CLSE:
            print('!! CLSE，拒绝'); return
    buf = bytearray()
    while True:
        m = recv(s)
        if not m:
            break
        c, a0, a1, d = m
        if c == A_WRTE:
            buf += d
            send(s, A_OKAY, a0, 1)
        elif c == A_CLSE:
            break
    print('---- 输出 %d 字节 ----' % len(buf))
    sys.stdout.write(buf.decode('utf-8', 'replace'))
    print('---- 结束 ----')
    s.close()


if __name__ == '__main__':
    main()
