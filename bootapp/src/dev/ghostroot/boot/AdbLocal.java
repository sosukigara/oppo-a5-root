package dev.ghostroot.boot;

import android.util.Log;
import java.io.*;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;

final class AdbLocal {
    static final int AUTH = 0x48545541, CNXN = 0x4e584e43, OPEN = 0x4e45504f,
            OKAY = 0x4b41594f, CLSE = 0x45534c43, WRTE = 0x45545257;
    static final byte[] DI = hex("3021300906052b0e03021a05000414");

    static byte[] hex(String s) {
        byte[] o = new byte[s.length() / 2];
        for (int i = 0; i < o.length; i++)
            o[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return o;
    }

    static RSAPrivateKey readKey(String path) throws Exception {
        BufferedReader r = new BufferedReader(new FileReader(path));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) {
            if (line.startsWith("---")) continue;
            sb.append(line.trim());
        }
        r.close();
        byte[] der = android.util.Base64.decode(sb.toString(), android.util.Base64.DEFAULT);
        return (RSAPrivateKey) KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    static byte[] signToken(RSAPrivateKey k, byte[] token) {
        int nbytes = (k.getModulus().bitLength() + 7) / 8;
        byte[] di = new byte[DI.length + token.length];
        System.arraycopy(DI, 0, di, 0, DI.length);
        System.arraycopy(token, 0, di, DI.length, token.length);
        byte[] em = new byte[nbytes];
        em[0] = 0; em[1] = 1;
        int ps = nbytes - di.length - 3;
        for (int i = 0; i < ps; i++) em[2 + i] = (byte) 0xff;
        em[2 + ps] = 0;
        System.arraycopy(di, 0, em, 3 + ps, di.length);
        BigInteger s = new BigInteger(1, em).modPow(k.getPrivateExponent(), k.getModulus());
        byte[] out = s.toByteArray();
        byte[] sig = new byte[nbytes];
        int off = nbytes - out.length;
        System.arraycopy(out, Math.max(0, -off), sig, Math.max(0, off), Math.min(out.length, nbytes));
        return sig;
    }

    static void send(OutputStream o, int cmd, int a0, int a1, byte[] data) throws IOException {
        int csum = 0;
        for (byte b : data) csum += (b & 0xff);
        ByteBuffer b = ByteBuffer.allocate(24 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(cmd); b.putInt(a0); b.putInt(a1); b.putInt(data.length);
        b.putInt(csum); b.putInt(cmd ^ 0xffffffff);
        b.put(data);
        o.write(b.array());
        o.flush();
    }

    static int[] read(InputStream in, byte[] payload) throws IOException {
        byte[] h = new byte[24];
        int off = 0;
        while (off < 24) {
            int n = in.read(h, off, 24 - off);
            if (n < 0) throw new EOFException("header");
            off += n;
        }
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = b.getInt(), a0 = b.getInt(), a1 = b.getInt(), len = b.getInt(),
                cs = b.getInt(), magic = b.getInt();
        if (magic != (cmd ^ 0xffffffff)) throw new IOException("bad magic");
        if (len > 1024 * 1024) throw new IOException("len " + len);
        byte[] p = new byte[len];
        off = 0;
        while (off < len) {
            int n = in.read(p, off, len - off);
            if (n < 0) throw new EOFException("body");
            off += n;
        }
        System.arraycopy(p, 0, payload, 0, len);
        return new int[]{cmd, a0, a1, len};
    }

    static void run(String keyPath, String cmd) {
        try {
            Socket s = new Socket("127.0.0.1", 5555);
            s.setSoTimeout(60000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            RSAPrivateKey key = readKey(keyPath);
            byte[] buf = new byte[1 << 20];
            byte[] cnxn = "host::features=cmd,shell_v2,stat_v2\0".getBytes(StandardCharsets.US_ASCII);
            send(out, CNXN, 0x01000001, 1048576, cnxn);
            boolean authed = false;
            for (int round = 0; round < 8; round++) {
                int[] h = read(in, buf);
                int cmdId = h[0];
                if (cmdId == AUTH && h[1] == 1) {
                    byte[] token = new byte[h[3]];
                    System.arraycopy(buf, 0, token, 0, h[3]);
                    byte[] sig = signToken(key, token);
                    send(out, AUTH, 2, 0, sig);
                    Log.i("GhostBoot", "adb auth sent");
                } else if (cmdId == CNXN) {
                    authed = true;
                    Log.i("GhostBoot", "adb connected");
                    break;
                } else {
                    Log.i("GhostBoot", "adb unexpected cmd=" + Integer.toHexString(cmdId));
                }
            }
            if (!authed) { Log.i("GhostBoot", "adb auth failed"); return; }
            byte[] op = ("shell:" + cmd + "\0").getBytes(StandardCharsets.UTF_8);
            send(out, OPEN, 1, 0, op);
            int devid = 0;
            long deadline = System.currentTimeMillis() + 600000;
            while (System.currentTimeMillis() < deadline) {
                int[] h = read(in, buf);
                if (h[0] == OKAY) {
                    devid = h[1];
                } else if (h[0] == WRTE) {
                    Log.i("GhostBoot", "adb out: " + new String(buf, 0, h[3], StandardCharsets.UTF_8).trim());
                    send(out, OKAY, 1, devid, new byte[0]);
                } else if (h[0] == CLSE) {
                    Log.i("GhostBoot", "adb clse");
                    break;
                }
            }
            s.close();
        } catch (Throwable t) {
            Log.i("GhostBoot", "adb fail " + t);
        }
    }
}
