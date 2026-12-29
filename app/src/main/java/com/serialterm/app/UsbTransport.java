package com.serialterm.app;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;

import com.hoho.android.usbserial.driver.CdcAcmSerialDriver;
import com.hoho.android.usbserial.driver.Ch34xSerialDriver;
import com.hoho.android.usbserial.driver.Cp21xxSerialDriver;
import com.hoho.android.usbserial.driver.FtdiSerialDriver;
import com.hoho.android.usbserial.driver.ProlificSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;

import java.io.IOException;

/** USB 转串口（CH340/CH341/CH343/CH9102、CP210x、FTDI、PL2303、CDC-ACM 等）。 */
public class UsbTransport implements Transport {

    /** 未识别芯片时依次尝试的驱动 */
    private static final Class<?>[] FALLBACK_DRIVERS = {
            Ch34xSerialDriver.class,
            CdcAcmSerialDriver.class,
            Cp21xxSerialDriver.class,
            FtdiSerialDriver.class,
            ProlificSerialDriver.class
    };

    private final UsbManager usbManager;
    private final UsbDevice device;

    private UsbDeviceConnection connection;
    private UsbSerialPort port;

    private final int baudRate;
    private final int dataBits;
    private final int stopBits;
    private final int parity;
    private final int flowControl;
    private final boolean dtr;
    private final boolean rts;

    public UsbTransport(UsbManager usbManager, UsbDevice device, UsbSerialPort port,
                        int baudRate, int dataBits, int stopBits, int parity,
                        int flowControl, boolean dtr, boolean rts) {
        this.usbManager = usbManager;
        this.device = device;
        this.port = port;
        this.baudRate = baudRate;
        this.dataBits = dataBits;
        this.stopBits = stopBits;
        this.parity = parity;
        this.flowControl = flowControl;
        this.dtr = dtr;
        this.rts = rts;
    }

    @Override
    public void open() throws IOException {
        if (!usbManager.hasPermission(device)) {
            throw new IOException("没有该 USB 设备的访问权限，请重新插拔后授权");
        }
        connection = usbManager.openDevice(device);
        if (connection == null) {
            throw new IOException("无法打开 USB 设备（可能被其他程序占用）");
        }

        UsbSerialPort p = port;
        if (p == null) {
            p = probePort(connection);
            if (p == null) {
                close();
                throw new IOException("无法识别该设备的串口类型（请确认是 USB-TTL 模块）");
            }
            port = p;
        } else {
            p.open(connection);
        }

        try {
            port.setParameters(baudRate, dataBits, stopBits, parity);
        } catch (IOException e) {
            close();
            throw e;
        }
        try {
            port.setFlowControl(flowControlOf(flowControl));
        } catch (Exception ignore) {
            // 部分芯片不支持该流控模式，忽略
        }
        try {
            port.setDTR(dtr);
            port.setRTS(rts);
        } catch (Exception ignore) {
            // 某些 CDC 设备不支持，忽略
        }
    }

    /** 未识别芯片时逐个尝试已知驱动，成功打开即返回。 */
    private UsbSerialPort probePort(UsbDeviceConnection conn) {
        for (Class<?> cls : FALLBACK_DRIVERS) {
            try {
                UsbSerialDriver driver = (UsbSerialDriver) cls.getConstructor(UsbDevice.class)
                        .newInstance(device);
                if (driver.getPorts().isEmpty()) continue;
                UsbSerialPort candidate = driver.getPorts().get(0);
                candidate.open(conn);
                return candidate;
            } catch (Exception ignore) {
                // 不匹配或打开失败，换下一个驱动
            }
        }
        return null;
    }

    @Override
    public void close() {
        if (port != null) {
            try {
                port.close();
            } catch (Exception ignore) {
            }
            port = null;
        }
        if (connection != null) {
            try {
                connection.close();
            } catch (Exception ignore) {
            }
            connection = null;
        }
    }

    @Override
    public int read(byte[] buffer, int timeoutMs) throws IOException {
        UsbSerialPort p = port;
        if (p == null) return -1;
        try {
            return p.read(buffer, timeoutMs);
        } catch (IOException e) {
            // 拔出设备时常见，按通道关闭处理
            return -1;
        }
    }

    @Override
    public void write(byte[] data, int timeoutMs) throws IOException {
        UsbSerialPort p = port;
        if (p == null) throw new IOException("串口未打开");
        p.write(data, timeoutMs);
    }

    @Override
    public String describe() {
        return "USB " + device.getDeviceName();
    }

    /** 界面顺序：0 无 / 1 RTS-CTS / 2 XON-XOFF / 3 DTR-DSR */
    private static UsbSerialPort.FlowControl flowControlOf(int index) {
        switch (index) {
            case 1:
                return UsbSerialPort.FlowControl.RTS_CTS;
            case 2:
                return UsbSerialPort.FlowControl.XON_XOFF;
            case 3:
                return UsbSerialPort.FlowControl.DTR_DSR;
            default:
                return UsbSerialPort.FlowControl.NONE;
        }
    }
}
