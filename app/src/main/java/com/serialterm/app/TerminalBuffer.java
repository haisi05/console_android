package com.serialterm.app;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 串口终端文本缓冲：处理回车换行、退格、制表符，并过滤 ANSI 转义序列（保留文本，忽略颜色/光标控制）。
 */
public class TerminalBuffer {

    private static final int MAX_CHARS = 240_000;
    private static final int TRIM_TO = 160_000;

    private final StringBuilder sb = new StringBuilder();
    private final ByteArrayOutputStream textRun = new ByteArrayOutputStream();

    private int escState = 0;          // 0 普通, 1 ESC, 2 CSI, 3 OSC
    private final StringBuilder csiParams = new StringBuilder();
    private boolean pendingCR = false;
    private boolean changed = false;

    public synchronized boolean append(byte[] data, int len) {
        changed = false;
        for (int i = 0; i < len; i++) {
            int b = data[i] & 0xFF;

            if (escState == 1) {
                if (b == '[') {
                    escState = 2;
                    csiParams.setLength(0);
                } else if (b == ']') {
                    escState = 3;
                } else {
                    escState = 0;
                }
                continue;
            }
            if (escState == 2) {
                if (b >= 0x40 && b <= 0x7E) {
                    handleCsi(csiParams.toString(), (char) b);
                    escState = 0;
                    csiParams.setLength(0);
                } else if (csiParams.length() < 16) {
                    csiParams.append((char) b);
                }
                continue;
            }
            if (escState == 3) {
                if (b == 0x07 || b == '\\') escState = 0;
                continue;
            }

            if (b == 0x1B) {
                flushText();
                escState = 1;
                continue;
            }
            if (b < 0x20 || b == 0x7F) {
                flushText();
                handleControl(b);
                continue;
            }
            // 普通可打印字节（含 UTF-8 多字节）
            if (pendingCR) {
                pendingCR = false;
                newLine();
            }
            textRun.write(b);
        }
        flushText();
        if (sb.length() > MAX_CHARS) {
            int cut = sb.length() - TRIM_TO;
            int nl = sb.indexOf("\n", cut);
            if (nl > 0) cut = nl + 1;
            sb.delete(0, cut);
            changed = true;
        }
        boolean result = changed;
        changed = false;
        return result;
    }

    private void handleControl(int b) {
        switch (b) {
            case 0x0D: // CR
                pendingCR = true;
                break;
            case 0x0A: // LF
                pendingCR = false;
                newLine();
                break;
            case 0x08: // BS
                if (pendingCR) {
                    pendingCR = false;
                    newLine();
                }
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') {
                    sb.deleteCharAt(sb.length() - 1);
                    changed = true;
                }
                break;
            case 0x09: { // TAB -> 对齐到 8 列
                if (pendingCR) {
                    pendingCR = false;
                    newLine();
                }
                int col = 0;
                for (int i = sb.length() - 1; i >= 0 && sb.charAt(i) != '\n'; i--) col++;
                int spaces = 8 - (col % 8);
                for (int i = 0; i < spaces; i++) sb.append(' ');
                changed = true;
                break;
            }
            case 0x07: // BEL
                break;
            default:
                break;
        }
    }

    private void handleCsi(String params, char finalChar) {
        if (finalChar == 'J' && (params.equals("2") || params.isEmpty())) {
            sb.setLength(0);
            changed = true;
        } else if (finalChar == 'K') {
            while (sb.length() > 0 && sb.charAt(sb.length() - 1) == ' ') {
                sb.deleteCharAt(sb.length() - 1);
                changed = true;
            }
        }
        // 其余 CSI（颜色、光标、模式）忽略
    }

    private void newLine() {
        sb.append('\n');
        changed = true;
    }

    private void flushText() {
        if (textRun.size() == 0) return;
        byte[] bytes = textRun.toByteArray();
        textRun.reset();
        sb.append(new String(bytes, StandardCharsets.UTF_8));
        changed = true;
    }

    public synchronized String getText() {
        return sb.toString();
    }

    public synchronized void clear() {
        sb.setLength(0);
        textRun.reset();
        escState = 0;
        pendingCR = false;
        changed = true;
    }

    /** 追加应用自己的提示文本（不走 ANSI 解析）。 */
    public synchronized void appendNotice(String text) {
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
        sb.append(text).append('\n');
        changed = true;
    }
}
