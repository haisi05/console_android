package com.serialterm.app;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * XMODEM-CRC / YMODEM 文件传输协议实现（批量模式，1024 字节数据包，CRC16-CCITT 校验）。
 *
 * <p>YMODEM 发送：等待接收方 'C' → 发送文件头包（文件名/大小）→ 逐块发送数据 → EOT → 空头包结束批次。
 * <p>YMODEM 接收：周期性发送 'C' → 接收文件头 → 逐块落盘 → 首个 EOT 回 ACK 并继续等待下一文件头。
 */
public final class YModem {

    public static final byte SOH = 0x01;
    public static final byte STX = 0x02;
    public static final byte EOT = 0x04;
    public static final byte ACK = 0x06;
    public static final byte NAK = 0x15;
    public static final byte CAN = 0x18;
    public static final byte CRC_C = 0x43; // 'C'

    private static final int BLOCK_DATA_1K = 1024;
    private static final int BLOCK_DATA_128 = 128;

    public interface Io {
        /** 读一个字节，超时返回 -1。 */
        int read(int timeoutMs) throws Exception;

        void write(byte[] data) throws Exception;

        /** 丢弃接收缓冲里的残留数据。 */
        void purge() throws Exception;
    }

    public interface Callback {
        void onProgress(String message, int percent);

        boolean isCancelled();
    }

    public static class Result {
        public boolean success;
        public String message = "";
        public long bytes;
        public String fileName = "";
    }

    private YModem() {
    }

    // ---------------------------------------------------------------- 公共工具

    public static int crc16(byte[] data, int offset, int len) {
        int crc = 0;
        for (int i = offset; i < offset + len; i++) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int j = 0; j < 8; j++) {
                if ((crc & 0x8000) != 0) {
                    crc = (crc << 1) ^ 0x1021;
                } else {
                    crc <<= 1;
                }
                crc &= 0xFFFF;
            }
        }
        return crc & 0xFFFF;
    }

    private static byte[] buildPacket(int seq, byte[] data, int dataLen, int blockSize) {
        if (blockSize != BLOCK_DATA_128) blockSize = BLOCK_DATA_1K;
        if (dataLen > blockSize) dataLen = blockSize;
        byte[] packet = new byte[3 + blockSize + 2];
        packet[0] = blockSize == BLOCK_DATA_128 ? SOH : STX;
        packet[1] = (byte) seq;
        packet[2] = (byte) (0xFF - seq);
        for (int i = 0; i < blockSize; i++) {
            packet[3 + i] = i < dataLen ? data[i] : 0x1A;
        }
        int crc = crc16(packet, 3, blockSize);
        packet[3 + blockSize] = (byte) ((crc >> 8) & 0xFF);
        packet[4 + blockSize] = (byte) (crc & 0xFF);
        return packet;
    }

    private static String sanitizeName(String name) {
        String n = name.replace('\u0000', ' ').trim();
        n = n.replace('/', '_').replace('\\', '_').replace("..", "_");
        if (n.isEmpty()) n = "received.bin";
        return n;
    }

    // ---------------------------------------------------------------- YMODEM 发送

    public static Result sendYModem(File file, Io io, Callback cb, int blockSize) throws Exception {
        Result result = new Result();
        result.fileName = file.getName();
        byte[] fileData = readAll(file);
        result.bytes = fileData.length;

        io.purge();
        cb.onProgress("等待接收方就绪（C）…", 0);
        if (!waitForStart(io, cb, true)) {
            result.message = "超时：接收方未发出 'C' 启动信号";
            return result;
        }

        // 文件头包：文件名 + 大小
        String header = file.getName() + "\u0000" + fileData.length + " 0 0 0\u0000";
        byte[] headerBytes = header.getBytes(StandardCharsets.UTF_8);
        byte[] headerBlock = new byte[BLOCK_DATA_128];
        System.arraycopy(headerBytes, 0, headerBlock, 0, Math.min(headerBytes.length, BLOCK_DATA_128 - 1));

        cb.onProgress("发送文件头：" + file.getName() + "（" + fileData.length + " 字节）", 1);
        io.write(buildPacket(0, headerBlock, headerBlock.length, BLOCK_DATA_128));
        int r = readResponse(io, cb, 10000);
        if (r != ACK) {
            result.message = "文件头未被确认（响应 0x" + Integer.toHexString(r) + "）";
            return result;
        }
        r = readResponse(io, cb, 3000);
        if (r != CRC_C) {
            result.message = "未收到数据阶段的 'C' 请求（响应 0x" + Integer.toHexString(r) + "）";
            return result;
        }

        int blockLen = blockSize == BLOCK_DATA_128 ? BLOCK_DATA_128 : BLOCK_DATA_1K;
        int total = (fileData.length + blockLen - 1) / blockLen;
        if (total == 0) total = 1;
        int offset = 0;
        for (int seq = 1; seq <= total; seq++) {
            if (checkCancel(cb)) {
                abort(io);
                result.message = "用户取消";
                return result;
            }
            int len = Math.min(blockLen, fileData.length - offset);
            byte[] chunk = new byte[Math.max(len, 0)];
            System.arraycopy(fileData, offset, chunk, 0, Math.max(len, 0));
            byte[] packet = buildPacket(seq & 0xFF, chunk, Math.max(len, 0), blockLen);

            boolean acked = false;
            for (int retry = 0; retry < 10 && !acked; retry++) {
                io.write(packet);
                int resp = readResponse(io, cb, 10000);
                if (resp == ACK) {
                    acked = true;
                } else if (resp == CAN) {
                    result.message = "接收方发送 CAN，传输中止";
                    return result;
                } else if (resp == CRC_C) {
                    // 接收方仍在等文件头之外的数据，重发一次
                    continue;
                }
            }
            if (!acked) {
                abort(io);
                result.message = "第 " + seq + " 块多次重发仍失败";
                return result;
            }
            offset += len;
            int percent = 2 + (int) ((seq * 96L) / total);
            cb.onProgress("发送 " + offset + " / " + fileData.length + " 字节", percent);
        }

        // EOT 收尾
        boolean eotAcked = false;
        for (int retry = 0; retry < 5 && !eotAcked; retry++) {
            io.write(new byte[]{EOT});
            int resp = readResponse(io, cb, 6000);
            if (resp == ACK) {
                eotAcked = true;
            } else if (resp == NAK) {
                continue; // 第一个 EOT 被 NAK 是正常协议行为，重发
            }
        }
        if (!eotAcked) {
            result.message = "EOT 未被确认";
            return result;
        }

        // 批次结束：等待 'C' 后发空文件头
        int c = readResponse(io, cb, 8000);
        if (c != CRC_C) {
            // 有的接收端不等 'C' 直接结束，视为成功
            result.success = true;
            result.message = "传输完成（对端未请求结束确认）";
            cb.onProgress("传输完成", 100);
            return result;
        }
        byte[] empty = new byte[BLOCK_DATA_128];
        io.write(buildPacket(0, empty, 0, BLOCK_DATA_128));
        int finalAck = readResponse(io, cb, 6000);
        if (finalAck != ACK) {
            result.message = "批次结束包未被确认";
            return result;
        }

        result.success = true;
        result.message = "传输完成";
        cb.onProgress("传输完成：" + fileData.length + " 字节", 100);
        return result;
    }

    private static boolean waitForStart(Io io, Callback cb, boolean allowRetry) throws Exception {
        for (int attempt = 0; attempt < 20; attempt++) {
            if (checkCancel(cb)) return false;
            int b = io.read(1000);
            if (b == CRC_C || b == NAK) return true;
            if (b == CAN) return false;
        }
        return false;
    }

    private static int readResponse(Io io, Callback cb, int timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (checkCancel(cb)) return CAN;
            int b = io.read(Math.max(1, (int) (deadline - System.currentTimeMillis())));
            if (b >= 0) return b;
        }
        return -1;
    }

    private static void abort(Io io) {
        try {
            io.write(new byte[]{CAN, CAN});
        } catch (Exception ignore) {
        }
    }

    private static boolean checkCancel(Callback cb) {
        return cb != null && cb.isCancelled();
    }

    private static byte[] readAll(File file) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long len = raf.length();
            if (len > Integer.MAX_VALUE - 8) throw new IOException("文件过大");
            byte[] data = new byte[(int) len];
            raf.readFully(data);
            return data;
        }
    }

    // ---------------------------------------------------------------- YMODEM 接收

    /** 接收一个或多个文件（批量模式），直到对端发送空文件头结束批次。 */
    public static Result receiveYModem(File targetDir, Io io, Callback cb) throws Exception {
        Result result = new Result();
        io.purge();
        if (!targetDir.exists()) //noinspection ResultOfMethodCallIgnored
            targetDir.mkdirs();

        cb.onProgress("发送 'C'，等待文件头…", 0);
        Block header = waitHeader(io, cb);
        if (header == null) {
            result.message = "超时：未收到 YMODEM 文件头";
            return result;
        }
        if (header.type == CAN) {
            result.message = "对端取消传输";
            return result;
        }
        if (header.type == EOT) {
            io.write(new byte[]{ACK});
            result.success = true;
            result.message = "对端未发送文件";
            return result;
        }

        int fileCount = 0;
        long totalBytes = 0;
        String lastName = "";

        while (header != null && header.type >= 0) {
            String fileName = parseFileName(header.data);
            if (fileName.isEmpty()) {
                // 空文件头 = 批次结束
                io.write(new byte[]{ACK});
                break;
            }
            long fileSize = parseFileSize(header.data);
            fileName = sanitizeName(fileName);
            File target = uniqueFile(targetDir, fileName);
            lastName = target.getName();
            fileCount++;

            io.write(new byte[]{ACK});
            io.write(new byte[]{CRC_C});

            long written;
            try (RandomAccessFile out = new RandomAccessFile(target, "rw")) {
                out.setLength(0);
                written = receiveOneFile(io, cb, out, fileSize, target);
                if (written < 0) {
                    result.message = "传输中断";
                    result.bytes = totalBytes;
                    result.fileName = lastName;
                    return result;
                }
            }
            totalBytes += written;
            cb.onProgress("已接收 " + target.getName() + "（" + written + " 字节）", 100);

            // 等待下一个文件头
            io.write(new byte[]{CRC_C});
            header = readBlock(io, cb, 8000);
            if (header == null) break;
            if (header.type == EOT) {
                io.write(new byte[]{ACK});
                io.write(new byte[]{CRC_C});
                header = readBlock(io, cb, 8000);
                if (header == null) break;
            }
            if (header.type == CAN) break;
        }

        result.success = true;
        result.fileName = lastName;
        result.bytes = totalBytes;
        result.message = fileCount > 1
                ? "接收完成：" + fileCount + " 个文件，共 " + totalBytes + " 字节"
                : "接收完成：" + totalBytes + " 字节";
        cb.onProgress(result.message, 100);
        return result;
    }

    /** 接收单个文件的数据块，返回写入字节数；返回 -1 表示用户取消或对端取消。 */
    private static long receiveOneFile(Io io, Callback cb, RandomAccessFile out,
                                       long fileSize, File target) throws Exception {
        int expectedSeq = 1;
        long written = 0;
        int retries = 0;
        while (true) {
            if (checkCancel(cb)) {
                abort(io);
                return -1;
            }
            Block block = readBlock(io, cb, 10000);
            if (block == null || block.type < 0) {
                if (++retries > 10) {
                    return written;
                }
                io.write(new byte[]{NAK});
                continue;
            }
            retries = 0;
            if (block.type == EOT) {
                io.write(new byte[]{ACK});
                return written;
            }
            if (block.type == CAN) {
                return written;
            }
            if (block.seq == ((expectedSeq - 1) & 0xFF)) {
                io.write(new byte[]{ACK});
                continue;
            }
            if (block.seq != (expectedSeq & 0xFF)) {
                io.write(new byte[]{NAK});
                continue;
            }
            int writeLen = block.data.length;
            if (fileSize >= 0 && written + writeLen > fileSize) {
                writeLen = (int) Math.max(0, fileSize - written);
            }
            out.write(block.data, 0, writeLen);
            written += writeLen;
            expectedSeq++;
            io.write(new byte[]{ACK});
            int percent = fileSize > 0
                    ? (int) Math.min(99, written * 100 / fileSize)
                    : Math.min(99, expectedSeq);
            cb.onProgress("接收 " + written + (fileSize > 0 ? " / " + fileSize : "")
                    + " 字节", percent);
        }
    }

    private static Block waitHeader(Io io, Callback cb) throws Exception {
        io.write(new byte[]{CRC_C});
        Block header = readBlock(io, cb, 10000);
        int attempts = 0;
        while (header == null) {
            if (checkCancel(cb)) {
                abort(io);
                return null;
            }
            if (attempts >= 20) return null;
            attempts++;
            io.write(new byte[]{CRC_C});
            header = readBlock(io, cb, 3000);
        }
        return header;
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        int i = 1;
        while (f.exists() && i < 1000) {
            f = new File(dir, base + "(" + i + ")" + ext);
            i++;
        }
        return f;
    }

    private static String parseFileName(byte[] data) {
        int end = 0;
        while (end < data.length && data[end] != 0) end++;
        return new String(data, 0, end, StandardCharsets.UTF_8).trim();
    }

    private static long parseFileSize(byte[] data) {
        // 头部结构：文件名\0大小 修改时间 模式 序号\0
        int pos = 0;
        while (pos < data.length && data[pos] != 0) pos++;
        if (pos >= data.length) return -1;
        pos++;
        int end = pos;
        while (end < data.length && data[end] != 0) end++;
        String text = new String(data, pos, end - pos, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) return -1;
        String[] parts = text.split("\\s+");
        try {
            return Long.parseLong(parts[0]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ---------------------------------------------------------------- 数据包解析

    private static class Block {
        byte type;      // SOH/STX/EOT/CAN，或 -1 表示校验失败
        int seq;
        byte[] data;
    }

    private static Block readBlock(Io io, Callback cb, int timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        int header = -1;
        while (System.currentTimeMillis() < deadline) {
            if (checkCancel(cb)) return null;
            header = io.read(Math.max(1, (int) (deadline - System.currentTimeMillis())));
            if (header >= 0) break;
        }
        if (header < 0) return null;

        Block b = new Block();
        if (header == EOT || header == CAN) {
            b.type = (byte) header;
            return b;
        }
        if (header != SOH && header != STX) {
            b.type = -1;
            return b;
        }
        int blockSize = header == SOH ? BLOCK_DATA_128 : BLOCK_DATA_1K;

        int seq = readRequired(io, cb, 3000);
        int seqInv = readRequired(io, cb, 3000);
        if (seq < 0 || seqInv < 0) {
            b.type = -1;
            return b;
        }
        byte[] data = new byte[blockSize + 2];
        for (int i = 0; i < data.length; i++) {
            int v = readRequired(io, cb, 3000);
            if (v < 0) {
                b.type = -1;
                return b;
            }
            data[i] = (byte) v;
        }
        int crc = ((data[blockSize] & 0xFF) << 8) | (data[blockSize + 1] & 0xFF);
        int calc = crc16(data, 0, blockSize);
        if (crc != calc || (seq ^ seqInv) != 0xFF) {
            b.type = -1;
            return b;
        }
        b.type = (byte) header;
        b.seq = seq;
        b.data = new byte[blockSize];
        System.arraycopy(data, 0, b.data, 0, blockSize);
        return b;
    }

    private static int readRequired(Io io, Callback cb, int timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (checkCancel(cb)) return -1;
            int v = io.read(Math.max(1, (int) (deadline - System.currentTimeMillis())));
            if (v >= 0) return v;
        }
        return -1;
    }

    // ---------------------------------------------------------------- XMODEM

    /** XMODEM-CRC 发送（128 字节包）。 */
    public static Result sendXModem(File file, Io io, Callback cb, int blockSize) throws Exception {
        Result result = new Result();
        result.fileName = file.getName();
        byte[] fileData = readAll(file);
        result.bytes = fileData.length;
        io.purge();
        cb.onProgress("等待接收方就绪（C）…", 0);
        int start = -1;
        for (int i = 0; i < 20 && start < 0; i++) {
            if (checkCancel(cb)) {
                result.message = "用户取消";
                return result;
            }
            start = io.read(1000);
            if (start == CAN) {
                result.message = "对端取消";
                return result;
            }
        }
        if (start != CRC_C && start != NAK) {
            result.message = "超时：未收到接收方启动信号";
            return result;
        }

        int blockLen = blockSize == BLOCK_DATA_1K ? BLOCK_DATA_1K : BLOCK_DATA_128;
        int total = Math.max(1, (fileData.length + blockLen - 1) / blockLen);
        int offset = 0;
        for (int seq = 1; seq <= total; seq++) {
            int len = Math.min(blockLen, fileData.length - offset);
            byte[] chunk = new byte[Math.max(0, len)];
            System.arraycopy(fileData, offset, chunk, 0, Math.max(0, len));
            byte[] packet = buildPacket(seq & 0xFF, chunk, Math.max(0, len), blockLen);
            boolean acked = false;
            for (int retry = 0; retry < 10 && !acked; retry++) {
                if (checkCancel(cb)) {
                    abort(io);
                    result.message = "用户取消";
                    return result;
                }
                io.write(packet);
                int resp = readResponse(io, cb, 10000);
                if (resp == ACK) acked = true;
                else if (resp == CAN) {
                    result.message = "对端取消";
                    return result;
                }
            }
            if (!acked) {
                abort(io);
                result.message = "第 " + seq + " 块重发失败";
                return result;
            }
            offset += len;
            cb.onProgress("发送 " + offset + " / " + fileData.length + " 字节", (int) ((seq * 99L) / total));
        }
        boolean eotAcked = false;
        for (int retry = 0; retry < 10 && !eotAcked; retry++) {
            io.write(new byte[]{EOT});
            int resp = readResponse(io, cb, 5000);
            if (resp == ACK) eotAcked = true;
        }
        if (!eotAcked) {
            result.message = "EOT 未被确认";
            return result;
        }
        result.success = true;
        result.message = "传输完成";
        cb.onProgress("传输完成", 100);
        return result;
    }

    /** XMODEM-CRC 接收（128 字节包），返回保存的文件。 */
    public static Result receiveXModem(File targetDir, String fileName, Io io, Callback cb) throws Exception {
        Result result = new Result();
        io.purge();
        if (!targetDir.exists()) //noinspection ResultOfMethodCallIgnored
            targetDir.mkdirs();
        File target = uniqueFile(targetDir, sanitizeName(fileName));
        result.fileName = target.getName();
        cb.onProgress("发送 'C'，等待数据…", 0);

        try (RandomAccessFile out = new RandomAccessFile(target, "rw")) {
            out.setLength(0);
            int expectedSeq = 1;
            long written = 0;
            int retries = 0;
            io.write(new byte[]{CRC_C});
            while (true) {
                if (checkCancel(cb)) {
                    abort(io);
                    out.close();
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                    result.message = "用户取消";
                    return result;
                }
                Block b = readBlock(io, cb, 10000);
                if (b == null || b.type < 0) {
                    if (++retries > 10) {
                        result.message = "接收超时，已保存 " + written + " 字节";
                        result.bytes = written;
                        return result;
                    }
                    io.write(new byte[]{NAK});
                    continue;
                }
                retries = 0;
                if (b.type == EOT) {
                    io.write(new byte[]{ACK});
                    break;
                }
                if (b.type == CAN) {
                    result.message = "对端取消";
                    result.bytes = written;
                    return result;
                }
                if (b.seq == ((expectedSeq - 1) & 0xFF)) {
                    io.write(new byte[]{ACK});
                    continue;
                }
                if (b.seq != (expectedSeq & 0xFF)) {
                    io.write(new byte[]{NAK});
                    continue;
                }
                out.write(b.data, 0, b.data.length);
                written += b.data.length;
                expectedSeq++;
                io.write(new byte[]{ACK});
                cb.onProgress("接收 " + written + " 字节", Math.min(99, expectedSeq));
            }
            written = trimPadding(out, written);
            result.bytes = written;
        }
        result.success = true;
        result.message = "接收完成：" + result.bytes + " 字节";
        cb.onProgress("接收完成", 100);
        return result;
    }

    /** XMODEM 无文件长度信息，去掉末尾 0x1A(DOS EOF) 填充。 */
    private static long trimPadding(RandomAccessFile out, long written) {
        try {
            int pad = 0;
            while (pad < 1024 && pad < written) {
                out.seek(written - pad - 1);
                if ((out.read() & 0xFF) == 0x1A) pad++;
                else break;
            }
            if (pad > 0) {
                out.setLength(written - pad);
                return written - pad;
            }
        } catch (IOException ignore) {
        }
        return written;
    }
}
