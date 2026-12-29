# 安卓串口调试助手 (SerialTerm) 1.3

类似 SecureCRT 的安卓串口调试助手：USB 转串口 + 蓝牙 SPP，带 XMODEM / YMODEM 文件传输。

## 功能

| 分类 | 说明 |
| --- | --- |
| 通道 | USB 转串口（CH340/CH341/CH343/CH9102、CP210x、FTDI、PL2303、CDC-ACM）、蓝牙 SPP |
| 参数 | 波特率 300~921600（在连接弹窗内选择）、数据位 5-8、校验 无/奇/偶/标记/空格、停止位 1/1.5/2、流控 无/RTS-CTS/XON-XOFF/DTR-DSR、DTR/RTS |
| 终端 | 绿色荧光风格、CR/LF/CRLF 行尾选择（参数设置内）、退格键 0x08/0x7F、本地回显、HEX 发送（`01 03 00 0A`）、Ctrl+C、清屏、ANSI 转义序列过滤；命令行内嵌终端底部，输入行右侧即为发送按钮，回车发送；命令回显进终端历史；日志刷屏时保留输入行焦点，点击终端区即聚焦命令行 |
| 主界面布局 | 主界面只保留终端、命令行、快捷命令条；端口/波特率在右上角“连接 / 断开”弹窗内选择，其余功能收进右上角菜单 |
| 快捷命令 | 可自定义增删改、持久化保存，点按钮直接按当前行尾发送；命令条横向滚动，新增按钮为“＋” |
| 日志 | 导出时弹系统保存对话框，自选保存路径与文件名，默认按 `term_年月日时分秒.txt` 命名 |
| 传输 | XMODEM-CRC / YMODEM 发送/接收（包长 128/1024 可选，自动裁掉填充），带进度条与逐块日志；收发入口统一在右上角菜单 |

## 安装

1. 手机允许“安装未知应用”（设置 → 应用 → 特殊权限）。
2. 安装 `安卓串口调试助手-1.3.apk`（versionCode 4，versionName 1.3；签名 SHA-256：`cb7c18b5342f3505347f955a8d5b78dac71c0ebd7540b3ad64be3ed3bb8e3263`）。同签名可覆盖旧版升级。
3. 用 USB-OTG 转接头接 USB-TTL 模块（3.3V/5V 电平注意匹配），首次会弹“允许访问 USB 设备”。

## 使用

1. 打开 App → 右上角菜单“连接 / 断开” → 刷新端口 → 选择 `CH34x /dev/bus/usb/...` 之类的设备。
2. 选波特率（默认 115200）→ 点“连接”。
3. 输入命令，行尾在参数设置中选择（嵌入式/U-Boot 一般用 `CR`），回车或点“发送”。

### YMODEM 传文件（推荐）

- 把文件发到开发板：先在对端执行接收命令，例如
  - U-Boot：`loady 0x82000000`（收到 `## Ready for binary (ymodem) download`）
  - BusyBox / Linux：`rx 文件名`
  - 部分板子：`sb` / `sz` 走 X/YMODEM
  再在 App 右上角菜单选“YMODEM 发送文件”，选文件即可。
- 从开发板上传文件到手机：先在对端执行发送命令（`sz 文件名` / `sb 文件名`），再在菜单选“YMODEM 接收文件”。收到的文件保存在
  `Android/data/com.serialterm.app/files/ymodem/`，完成后可直接分享/导出。

### 协议自测

`tools-test/YModemTest.java` 用一个内存管道模拟串口，对 YMODEM / XMODEM 做双向收发校验（0 字节、1 字节、1024、1025、300KB 均已通过）：

```bash
javac -d /tmp/ymcls app/src/main/java/com/serialterm/app/YModem.java tools-test/YModemTest.java
java -cp /tmp/ymcls YModemTest
```

## 重新构建

- 需要 JDK 17、Android SDK 34（platform + build-tools 34.0.0）、Gradle 8.7。
- `local.properties` 里写 `sdk.dir=/你的/Android/Sdk`，然后：
  ```bash
  gradle assembleRelease
  ```
- 产物：`app/build/outputs/apk/release/app-release.apk`
- 签名密钥与口令不入库（`keystore/`、`keystore.properties` 已在 `.gitignore` 忽略）。首次构建请自行生成密钥：
  ```bash
  keytool -genkeypair -v -keystore keystore/serialsigner.jks -alias serialterm \
    -keyalg RSA -keysize 2048 -validity 10000
  ```
  然后在仓库根目录新建 `keystore.properties`：
  ```properties
  storeFile=keystore/serialsigner.jks
  storePassword=你的库口令
  keyAlias=serialterm
  keyPassword=你的密钥口令
  ```
  没有该文件时 release 包自动回退 debug 签名。保留同一密钥才能覆盖升级安装。

## 已知限制

- 未实现 ZMODEM（协议状态机复杂，常用场景 X/YMODEM 已覆盖）；如需可后续加。
- 蓝牙在 Android 12+ 需要“附近设备”权限，第一次在连接弹窗点刷新时会申请。
- 文件传输期间终端不显示对端回显（输入流被协议独占），传输完成后自动恢复。
- YMODEM 只做了批量发送/接收与 128/1024 包长支持，未做 1K/G 可选协商参数（`ymodem-g` 等变体按 CRC16 标准实现）。
