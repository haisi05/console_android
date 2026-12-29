package com.serialterm.app;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.util.UUID;

/** 蓝牙 SPP（经典串口服务）。 */
public class BtTransport implements Transport {

    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private final BluetoothDevice device;
    private BluetoothSocket socket;
    private InputStream in;
    private OutputStream out;

    public BtTransport(BluetoothDevice device) {
        this.device = device;
    }

    @SuppressLint("MissingPermission")
    @Override
    public void open() throws IOException {
        BluetoothAdapter.getDefaultAdapter().cancelDiscovery();
        socket = device.createRfcommSocketToServiceRecord(SPP_UUID);
        socket.connect();
        in = socket.getInputStream();
        out = socket.getOutputStream();
    }

    @Override
    public void close() {
        try {
            if (socket != null) socket.close();
        } catch (Exception ignore) {
        }
        socket = null;
        in = null;
        out = null;
    }

    @Override
    public int read(byte[] buffer, int timeoutMs) throws IOException {
        if (socket == null || in == null) return -1;
        long deadline = System.currentTimeMillis() + Math.max(1, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            try {
                if (in.available() > 0) {
                    int n = in.read(buffer);
                    return n < 0 ? -1 : n;
                }
                Thread.sleep(20);
            } catch (SocketTimeoutException te) {
                return 0;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return -1;
            }
        }
        return 0;
    }

    @Override
    public void write(byte[] data, int timeoutMs) throws IOException {
        if (out == null) throw new IOException("蓝牙连接未建立");
        out.write(data);
        out.flush();
    }

    @SuppressLint("MissingPermission")
    @Override
    public String describe() {
        String name;
        try {
            name = device.getName();
        } catch (Exception e) {
            name = "未知设备";
        }
        return "蓝牙 " + (name == null ? device.getAddress() : name);
    }
}
