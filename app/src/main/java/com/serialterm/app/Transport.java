package com.serialterm.app;

import java.io.IOException;

/** 串口传输层抽象：USB 转串口与蓝牙 SPP 共用同一套读写接口。 */
public interface Transport {

    /** 打开通道，阻塞直到成功或抛异常（请在工作线程调用）。 */
    void open() throws IOException;

    void close();

    /**
     * 读取数据。
     *
     * @return 实际读取字节数；0 表示超时无数据；-1 表示对端关闭
     */
    int read(byte[] buffer, int timeoutMs) throws IOException;

    void write(byte[] data, int timeoutMs) throws IOException;

    String describe();
}
