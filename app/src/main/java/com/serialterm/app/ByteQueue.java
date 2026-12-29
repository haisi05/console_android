package com.serialterm.app;

/**
 * 线程安全的字节队列，供 YMODEM 收包时按超时逐字节读取。
 */
public class ByteQueue {

    private final java.util.ArrayDeque<byte[]> chunks = new java.util.ArrayDeque<>();
    private int headOffset = 0;

    public synchronized void put(byte[] data, int len) {
        if (len <= 0) return;
        byte[] copy = new byte[len];
        System.arraycopy(data, 0, copy, 0, len);
        chunks.addLast(copy);
        notifyAll();
    }

    /** 读取一个字节，超时返回 -1。 */
    public synchronized int read(int timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + Math.max(1, timeoutMs);
        while (true) {
            if (!chunks.isEmpty()) {
                byte[] first = chunks.peekFirst();
                int b = first[headOffset++] & 0xFF;
                if (headOffset >= first.length) {
                    chunks.pollFirst();
                    headOffset = 0;
                }
                return b;
            }
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) return -1;
            wait(remain);
        }
    }

    public synchronized int available() {
        int total = 0;
        int i = 0;
        for (byte[] c : chunks) {
            total += (i == 0) ? c.length - headOffset : c.length;
            i++;
        }
        return total;
    }

    public synchronized void clear() {
        chunks.clear();
        headOffset = 0;
    }
}
