package com.serialterm.app;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;

/** 管理一条串口通道的打开、关闭、读取线程与写入。 */
public class SerialSession {

    private static final String TAG = "SerialSession";

    public interface Listener {
        void onData(byte[] data, int len);

        void onStateChanged(boolean connected, String message);
    }

    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile Transport transport;
    private volatile boolean running;
    private Thread readerThread;

    /** 非空时数据进入队列（YMODEM 传输期间独占输入流） */
    private volatile ByteQueue sink;
    private volatile long lastRxTime = 0;

    public SerialSession(Listener listener) {
        this.listener = listener;
    }

    public boolean isConnected() {
        return running && transport != null;
    }

    public Transport getTransport() {
        return transport;
    }

    public long getLastRxTime() {
        return lastRxTime;
    }

    /** 在工作线程调用：打开通道并启动读取线程。 */
    public void open(Transport t) throws IOException {
        try {
            t.open();
        } catch (IOException e) {
            try {
                t.close();
            } catch (Exception ignore) {
            }
            throw e;
        }
        transport = t;
        running = true;
        readerThread = new Thread(() -> {
            byte[] buf = new byte[4096];
            while (running) {
                Transport tp = transport;
                if (tp == null) break;
                int n;
                try {
                    n = tp.read(buf, 200);
                } catch (IOException e) {
                    Log.w(TAG, "read error: " + e.getMessage());
                    break;
                }
                if (n > 0) {
                    lastRxTime = System.currentTimeMillis();
                    ByteQueue q = sink;
                    if (q != null) {
                        q.put(buf, n);
                    } else {
                        final byte[] copy = new byte[n];
                        System.arraycopy(buf, 0, copy, 0, n);
                        main.post(() -> listener.onData(copy, copy.length));
                    }
                } else if (n < 0) {
                    break;
                }
            }
            boolean wasRunning = running;
            running = false;
            if (wasRunning) {
                main.post(() -> listener.onStateChanged(false, "连接已断开"));
            }
        }, "serial-reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    public void close() {
        running = false;
        sink = null;
        Transport t = transport;
        transport = null;
        if (t != null) {
            try {
                t.close();
            } catch (Exception ignore) {
            }
        }
        if (readerThread != null) {
            readerThread.interrupt();
            readerThread = null;
        }
    }

    public void write(byte[] data) throws IOException {
        Transport t = transport;
        if (t == null || !running) throw new IOException("串口未连接");
        synchronized (this) {
            t.write(data, 2000);
        }
    }

    public void setSink(ByteQueue queue) {
        this.sink = queue;
    }

    public void clearSink() {
        this.sink = null;
    }

    /** 通知 UI 状态（主线程）。 */
    public void notifyState(boolean connected, String message) {
        main.post(() -> listener.onStateChanged(connected, message));
    }
}
