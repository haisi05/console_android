import com.serialterm.app.YModem;

import java.io.*;
import java.util.Arrays;
import java.util.Random;

/** 用管道模拟串口，验证 YMODEM / XMODEM 收发链路。 */
public class YModemTest {

    static class PipeIo implements YModem.Io {
        private final InputStream in;
        private final OutputStream out;
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private int pos = 0;

        PipeIo(InputStream in, OutputStream out) {
            this.in = in;
            this.out = out;
        }

        @Override
        public int read(int timeoutMs) throws Exception {
            if (pos < pending.size()) return pending.toByteArray()[pos++] & 0xFF;
            long deadline = System.currentTimeMillis() + Math.max(1, timeoutMs);
            while (System.currentTimeMillis() < deadline) {
                int av = in.available();
                if (av > 0) {
                    byte[] b = new byte[av];
                    int n = in.read(b);
                    if (n > 0) {
                        pending.reset();
                        pending.write(b, 0, n);
                        pos = 0;
                        return pending.toByteArray()[pos++] & 0xFF;
                    }
                }
                Thread.sleep(2);
            }
            return -1;
        }

        @Override
        public void write(byte[] data) throws Exception {
            out.write(data);
            out.flush();
        }

        @Override
        public void purge() {
            pending.reset();
            pos = 0;
            try {
                while (in.available() > 0) in.read(new byte[in.available()]);
            } catch (IOException ignore) {
            }
        }
    }

    static class Cb implements YModem.Callback {
        public void onProgress(String message, int percent) {
            if (percent == 100) System.out.println("  [cb] " + message);
        }

        public boolean isCancelled() {
            return false;
        }
    }

    public static void main(String[] args) throws Exception {
        File dir = new File("/tmp/ymtest");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();

        testYModem(dir, 0, "empty.bin", 1024);
        testYModem(dir, 1, "one.bin", 1024);
        testYModem(dir, 1024, "exact1k.bin", 1024);
        testYModem(dir, 1025, "over1k.bin", 1024);
        testYModem(dir, 300000, "big.bin", 1024);
        testYModem(dir, 1, "b128_one.bin", 128);
        testYModem(dir, 128, "b128_exact.bin", 128);
        testYModem(dir, 129, "b128_over.bin", 128);
        testYModem(dir, 100000, "b128_big.bin", 128);
        testXModem(dir, 2000, "xmodem.bin", 1024);
        testXModem(dir, 2000, "xmodem128.bin", 128);
        System.out.println("ALL TESTS DONE");
    }

    static byte[] randomBytes(int len, long seed) {
        byte[] b = new byte[len];
        new Random(seed).nextBytes(b);
        return b;
    }

    static File makeFile(File dir, String name, int size) throws IOException {
        File f = new File(dir, "src_" + name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(randomBytes(size, name.hashCode()));
        }
        return f;
    }

    static void testYModem(File dir, int size, String name, int blockSize) throws Exception {
        File src = makeFile(dir, name, size);
        PipedOutputStream aOut = new PipedOutputStream();
        PipedInputStream bIn = new PipedInputStream(aOut, 65536);
        PipedOutputStream bOut = new PipedOutputStream();
        PipedInputStream aIn = new PipedInputStream(bOut, 65536);

        PipeIo senderIo = new PipeIo(aIn, aOut);
        PipeIo receiverIo = new PipeIo(bIn, bOut);

        File recvDir = new File(dir, "recv");
        //noinspection ResultOfMethodCallIgnored
        recvDir.mkdirs();
        for (File f : recvDir.listFiles()) //noinspection ResultOfMethodCallIgnored
            f.delete();

        final YModem.Result[] rx = new YModem.Result[1];
        Thread receiver = new Thread(() -> {
            try {
                rx[0] = YModem.receiveYModem(recvDir, receiverIo, new Cb());
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        receiver.start();
        Thread.sleep(100);

        YModem.Result tx = YModem.sendYModem(src, senderIo, new Cb(), blockSize);
        receiver.join(30000);

        File received = rx[0] == null ? null : new File(recvDir, rx[0].fileName);
        boolean same = received != null && received.exists()
                && Arrays.equals(readAll(src), readAll(received));
        System.out.println("YMODEM " + name + " size=" + size + " block=" + blockSize
                + " tx=" + tx.success + " rx=" + (rx[0] != null && rx[0].success)
                + " same=" + same + " rxMsg=" + (rx[0] == null ? "-" : rx[0].message)
                + " txMsg=" + tx.message);
        if (!same) throw new AssertionError("YMODEM mismatch: " + name);
    }

    static void testXModem(File dir, int size, String name, int blockSize) throws Exception {
        File src = makeFile(dir, name, size);
        PipedOutputStream aOut = new PipedOutputStream();
        PipedInputStream bIn = new PipedInputStream(aOut, 65536);
        PipedOutputStream bOut = new PipedOutputStream();
        PipedInputStream aIn = new PipedInputStream(bOut, 65536);
        PipeIo senderIo = new PipeIo(aIn, aOut);
        PipeIo receiverIo = new PipeIo(bIn, bOut);

        File recvDir = new File(dir, "recvx");
        //noinspection ResultOfMethodCallIgnored
        recvDir.mkdirs();
        for (File f : recvDir.listFiles()) //noinspection ResultOfMethodCallIgnored
            f.delete();

        final YModem.Result[] rx = new YModem.Result[1];
        Thread receiver = new Thread(() -> {
            try {
                rx[0] = YModem.receiveXModem(recvDir, "x.bin", receiverIo, new Cb());
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        receiver.start();
        Thread.sleep(100);
        YModem.Result tx = YModem.sendXModem(src, senderIo, new Cb(), blockSize);
        receiver.join(30000);

        File received = rx[0] == null ? null : new File(recvDir, rx[0].fileName);
        boolean exact = received != null && received.exists()
                && Arrays.equals(readAll(src), readAll(received));
        boolean padded = received != null && received.exists()
                && received.length() >= size;
        System.out.println("XMODEM " + name + " size=" + size + " block=" + blockSize
                + " tx=" + tx.success + " rx=" + (rx[0] != null && rx[0].success)
                + " exact=" + exact + " padded=" + padded);
        if (!padded) throw new AssertionError("XMODEM mismatch");
    }

    static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bos.write(b, 0, n);
            return bos.toByteArray();
        }
    }
}
