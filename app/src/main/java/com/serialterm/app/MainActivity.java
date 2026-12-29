package com.serialterm.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.hoho.android.usbserial.driver.Ch34xSerialDriver;
import com.hoho.android.usbserial.driver.ProbeTable;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends AppCompatActivity implements SerialSession.Listener {

    private static final String ACTION_USB_PERMISSION = "com.serialterm.app.USB_PERMISSION";

    private static final int[] BAUDS = {300, 1200, 2400, 4800, 9600, 19200, 38400, 57600,
            115200, 230400, 460800, 921600};
    private static final int DEFAULT_BAUD_INDEX = 8;

    private static final String[] EOL_LABELS = {"无", "CR", "LF", "CRLF"};
    private static final String[] DATA_BITS = {"5", "6", "7", "8"};
    private static final String[] PARITIES = {"无 (None)", "奇 (Odd)", "偶 (Even)", "标记 (Mark)", "空格 (Space)"};
    private static final String[] STOP_BITS = {"1", "1.5", "2"};
    private static final String[] FLOWS = {"无", "RTS/CTS 硬件流控", "XON/XOFF 软件流控", "DTR/DSR 硬件流控"};
    private static final String[] BACKSPACES = {"0x08 (BS)", "0x7F (DEL)"};
    private static final int[] BLOCK_SIZES = {128, 1024};
    private static final String[] BLOCK_LABELS = {"128 字节", "1024 字节 (1K)"};

    private static final String PREFS_NAME = "serialterm_prefs";
    private static final String KEY_QUICK_CMDS = "quick_cmds";

    private static class PortEntry {
        String label;
        UsbDevice usbDevice;
        UsbSerialPort usbPort;
        BluetoothDevice btDevice;

        boolean isUsb() {
            return usbDevice != null;
        }
    }

    /** 自定义快捷命令：显示名称 + 命令内容，点击直接按当前 EOL 发送。 */
    private static class QuickCmd {
        String label;
        String command;

        QuickCmd(String label, String command) {
            this.label = label == null ? "" : label;
            this.command = command == null ? "" : command;
        }

        String display() {
            return TextUtils.isEmpty(label) ? command : label;
        }
    }

    // 视图（主界面只保留终端、命令行、快捷命令；端口/波特率在连接弹窗内）
    private Spinner spPortDlg, spBaudDlg;
    private EditText etInput;
    private TextView tvTerminal, tvState, tvHint, tvProgress;
    private ScrollView svTerminal;
    private ProgressBar pbTransfer;
    private LinearLayout boxProgress, chipBox;
    private Button btnSend, btnQuickAdd;
    private ImageButton btnMenu;

    // 状态
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final TerminalBuffer term = new TerminalBuffer();
    private final List<PortEntry> ports = new ArrayList<>();
    private final List<String> portLabels = new ArrayList<>();
    private int portPos = -1;
    private final List<QuickCmd> quickCmds = new ArrayList<>();
    private SerialSession session;
    private UsbManager usbManager;
    private UsbSerialProber prober;
    private BluetoothAdapter btAdapter;
    private SharedPreferences prefs;

    private volatile boolean transferRunning;
    private volatile boolean transferCancel;
    private Thread transferThread;
    private PortEntry pendingUsbEntry;
    private boolean connectAfterBtGrant = false;
    private boolean btPermissionAsked = false;

    // 参数
    private int baudRate = BAUDS[DEFAULT_BAUD_INDEX];
    private int dataBits = 8;
    private int stopBits = 1;
    private int parity = 0;
    private int flowControl = 0;
    private int backspaceByte = 0x08;
    private int eolIndex = 1; // 默认 CR
    private int xferBlockSize = 1024; // 发送包长：128 / 1024
    private boolean localEcho = false;
    private boolean autoScroll = true;
    private boolean hexSend = false;
    private boolean dtrOn = true;
    private boolean rtsOn = true;

    private boolean flushPending = false;
    private boolean receiverRegistered = false;

    private ActivityResultLauncher<String[]> openDocumentLauncher;
    private ActivityResultLauncher<String> createDocLauncher;
    private ActivityResultLauncher<String> btPermissionLauncher;

    private final Runnable flushRunnable = () -> {
        flushPending = false;
        // 日志刷新期间保留输入框焦点：刷新前后记录并恢复，避免刷屏打断输入
        boolean hadFocus = etInput != null && etInput.hasFocus();
        tvTerminal.setText(term.getText());
        if (autoScroll) scrollTerminalToBottom();
        if (hadFocus && etInput != null) {
            etInput.requestFocus();
        }
    };

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                PortEntry entry = pendingUsbEntry;
                pendingUsbEntry = null;
                if (granted && entry != null) {
                    doConnect(entry);
                } else if (device != null) {
                    toast(getString(R.string.msg_permission_denied));
                    refreshPorts();
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)
                    || UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                refreshPorts();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        btAdapter = BluetoothAdapter.getDefaultAdapter();
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);

        bindViews();
        loadQuickCmds();
        renderChips();
        setupListeners();

        session = new SerialSession(this);

        openDocumentLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenDocument(), this::onFilePicked);
        createDocLauncher = registerForActivityResult(
                new ActivityResultContracts.CreateDocument("text/plain"), this::writeLogToUri);
        btPermissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(), granted -> {
                    if (granted) {
                        refreshPorts();
                        PortEntry e = selectedEntry();
                        if (connectAfterBtGrant && e != null && !e.isUsb()) doConnect(e);
                    } else {
                        toast(getString(R.string.msg_permission_denied));
                    }
                    connectAfterBtGrant = false;
                });

        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(usbReceiver, filter);
        }
        receiverRegistered = true;

        refreshPorts();
        term.appendNotice("串口终端就绪。请连接 USB 串口模块或蓝牙 SPP 设备。");
        flushTerminal();
    }

    private void bindViews() {
        etInput = findViewById(R.id.etInput);
        tvTerminal = findViewById(R.id.tvTerminal);
        tvState = findViewById(R.id.tvState);
        tvProgress = findViewById(R.id.tvProgress);
        svTerminal = findViewById(R.id.svTerminal);
        pbTransfer = findViewById(R.id.pbTransfer);
        boxProgress = findViewById(R.id.boxProgress);
        chipBox = findViewById(R.id.chipBox);
        btnSend = findViewById(R.id.btnSend);
        btnQuickAdd = findViewById(R.id.btnQuickAdd);
        btnMenu = findViewById(R.id.btnMenu);
    }

    /** 状态提示条已从界面移除：空安全占位，避免空指针。 */
    private void hint(CharSequence text) {
        if (tvHint != null) tvHint.setText(text);
    }

    private void hint(int resId) {
        hint(getString(resId));
    }

    private int baudIndex() {
        for (int i = 0; i < BAUDS.length; i++) {
            if (BAUDS[i] == baudRate) return i;
        }
        return DEFAULT_BAUD_INDEX;
    }

    private ArrayAdapter<String> simpleAdapter(String[] items) {
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return adapter;
    }

    private static String[] toStrings(int[] values) {
        String[] out = new String[values.length];
        for (int i = 0; i < values.length; i++) out[i] = String.valueOf(values[i]);
        return out;
    }

    private void setupListeners() {
        btnSend.setOnClickListener(v -> sendInput());
        btnQuickAdd.setOnClickListener(v -> openQuickCmdManager());
        btnMenu.setOnClickListener(v -> showMenu());

        // 点击终端区域：聚焦底部输入框并弹出键盘，可直接在终端位置起手输入
        View.OnClickListener focusInput = v -> focusInputAndKeyboard();
        svTerminal.setOnClickListener(focusInput);
        tvTerminal.setOnClickListener(focusInput);

        etInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                sendInput();
                return true;
            }
            return false;
        });
    }

    private void focusInputAndKeyboard() {
        etInput.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(etInput, InputMethodManager.SHOW_IMPLICIT);
    }

    private void showMenu() {
        PopupMenu menu = new PopupMenu(this, btnMenu);
        menu.getMenu().add(0, 12, 0, R.string.menu_connect);
        menu.getMenu().add(0, 1, 1, R.string.menu_settings);
        menu.getMenu().add(0, 2, 2, R.string.menu_clear);
        menu.getMenu().add(0, 3, 3, R.string.menu_stop);
        menu.getMenu().add(0, 4, 4, R.string.menu_export_log);
        menu.getMenu().add(0, 5, 5, R.string.menu_xmodem_send);
        menu.getMenu().add(0, 6, 6, R.string.menu_xmodem_recv);
        menu.getMenu().add(0, 7, 7, R.string.menu_ymodem_send);
        menu.getMenu().add(0, 8, 8, R.string.menu_ymodem_recv);
        menu.getMenu().add(0, 11, 9, R.string.menu_ctrl_c);
        menu.getMenu().add(0, 9, 10, R.string.menu_quick_cmd);
        menu.getMenu().add(0, 10, 11, R.string.menu_about);
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 12:
                    openConnectDialog();
                    return true;
                case 1:
                    showSettingsDialog();
                    return true;
                case 2:
                    term.clear();
                    flushTerminal();
                    return true;
                case 3:
                    stopTransfer();
                    return true;
                case 4:
                    exportLog();
                    return true;
                case 5:
                    pickFileForSend(false); // XMODEM 发送
                    return true;
                case 6:
                    startReceive(false);    // XMODEM 接收
                    return true;
                case 7:
                    pickFileForSend(true);  // YMODEM 发送
                    return true;
                case 8:
                    startReceive(true);     // YMODEM 接收
                    return true;
                case 9:
                    openQuickCmdManager();
                    return true;
                case 11:
                    sendBytes(new byte[]{0x03}, false);
                    return true;
                case 10:
                    new AlertDialog.Builder(this)
                            .setTitle(R.string.app_name)
                            .setMessage(R.string.about_text)
                            .setPositiveButton(R.string.dlg_ok, null)
                            .show();
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
    }

    // ------------------------------------------------------------ 快捷命令

    private void loadQuickCmds() {
        quickCmds.clear();
        String raw = prefs.getString(KEY_QUICK_CMDS, null);
        boolean firstRun = raw == null;
        if (!TextUtils.isEmpty(raw)) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    quickCmds.add(new QuickCmd(o.optString("label"), o.optString("command")));
                }
            } catch (Exception ignore) {
            }
        }
        if (firstRun) {
            // 首次使用预置两条示例，用户可自行增删改
            quickCmds.add(new QuickCmd("help", "help"));
            quickCmds.add(new QuickCmd("status", "status"));
            saveQuickCmds();
        }
    }

    private void saveQuickCmds() {
        JSONArray arr = new JSONArray();
        for (QuickCmd c : quickCmds) {
            JSONObject o = new JSONObject();
            try {
                o.put("label", c.label);
                o.put("command", c.command);
            } catch (Exception ignore) {
            }
            arr.put(o);
        }
        prefs.edit().putString(KEY_QUICK_CMDS, arr.toString()).apply();
    }

    private void renderChips() {
        chipBox.removeAllViews();
        if (quickCmds.isEmpty()) {
            TextView hint = new TextView(this);
            hint.setText(R.string.qc_hint_empty);
            hint.setTextColor(ContextCompat.getColor(this, R.color.label));
            hint.setTextSize(12);
            hint.setPadding(24, 0, 24, 0);
            chipBox.addView(hint);
            return;
        }
        for (QuickCmd cmd : quickCmds) {
            Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
            b.setText(cmd.display());
            b.setTextColor(ContextCompat.getColor(this, R.color.colorAccent));
            b.setTextSize(12);
            b.setMinWidth(0);
            b.setMinHeight(0);
            b.setPadding(28, 0, 28, 0);
            b.setOnClickListener(v -> sendQuickCmd(cmd));
            b.setOnLongClickListener(v -> {
                openQuickCmdManager();
                return true;
            });
            chipBox.addView(b);
        }
    }

    private void openQuickCmdManager() {
        if (quickCmds.isEmpty()) {
            openEditor(-1);
            return;
        }
        String[] items = new String[quickCmds.size()];
        for (int i = 0; i < quickCmds.size(); i++) {
            QuickCmd c = quickCmds.get(i);
            items[i] = c.display() + "  —  " + c.command;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.menu_quick_cmd)
                .setItems(items, (d, which) -> openEditor(which))
                .setPositiveButton(R.string.qc_add, (d, w) -> openEditor(-1))
                .setNegativeButton(R.string.dlg_cancel, null)
                .show();
    }

    private void openEditor(int index) {
        QuickCmd existing = index >= 0 && index < quickCmds.size() ? quickCmds.get(index) : null;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, 0);

        EditText etLabel = new EditText(this);
        etLabel.setHint(R.string.qc_label_title);
        etLabel.setText(existing != null ? existing.label : "");
        EditText etCommand = new EditText(this);
        etCommand.setHint(R.string.qc_command_title);
        etCommand.setText(existing != null ? existing.command : "");
        box.addView(etLabel);
        box.addView(etCommand);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(existing == null ? R.string.qc_title_add : R.string.qc_title_edit)
                .setView(box)
                .setPositiveButton(R.string.dlg_ok, (d, w) -> {
                    String label = etLabel.getText().toString().trim();
                    String command = etCommand.getText().toString();
                    if (TextUtils.isEmpty(command)) {
                        toast(getString(R.string.qc_command_empty));
                        return;
                    }
                    if (existing == null) {
                        quickCmds.add(new QuickCmd(label, command));
                    } else {
                        existing.label = label;
                        existing.command = command;
                    }
                    saveQuickCmds();
                    renderChips();
                })
                .setNegativeButton(R.string.dlg_cancel, null);

        if (existing != null) {
            b.setNeutralButton(R.string.qc_delete, (d, w) -> {
                quickCmds.remove(index);
                saveQuickCmds();
                renderChips();
            });
        }
        b.show();
    }

    private void sendQuickCmd(QuickCmd cmd) {
        if (!session.isConnected()) {
            toast(getString(R.string.msg_not_connected));
            return;
        }
        if (transferRunning) {
            toast(getString(R.string.msg_need_stop));
            return;
        }
        byte[] payload = cmd.command.getBytes(StandardCharsets.UTF_8);
        byte[] eol = eolBytes();
        byte[] all = new byte[payload.length + eol.length];
        System.arraycopy(payload, 0, all, 0, payload.length);
        System.arraycopy(eol, 0, all, payload.length, eol.length);
        sendBytes(all, true);
    }

    // ------------------------------------------------------------ 端口枚举

    private void refreshPorts() {
        refreshPorts(false);
    }

    private void refreshPorts(boolean askBtPermission) {
        if (askBtPermission && btAdapter != null && !hasBtPermission()
                && Build.VERSION.SDK_INT >= 31 && !btPermissionAsked) {
            btPermissionAsked = true;
            btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT);
            return;
        }
        PortEntry current = selectedEntry();
        String currentLabel = current == null ? null : current.label;
        ports.clear();

        List<UsbSerialDriver> drivers = usbProber().findAllDrivers(usbManager);
        Set<String> matchedDevices = new HashSet<>();
        for (UsbSerialDriver driver : drivers) {
            List<UsbSerialPort> portList = driver.getPorts();
            matchedDevices.add(driver.getDevice().getDeviceName());
            for (int i = 0; i < portList.size(); i++) {
                PortEntry entry = new PortEntry();
                entry.usbDevice = driver.getDevice();
                entry.usbPort = portList.get(i);
                entry.label = chipName(driver) + " " + driver.getDevice().getDeviceName()
                        + (portList.size() > 1 ? (" #" + (i + 1)) : "")
                        + (usbManager.hasPermission(entry.usbDevice) ? "" : " (未授权)");
                ports.add(entry);
            }
        }

        // 内置驱动表没认出来的 USB 设备：列出来，连接时自动逐个驱动尝试
        for (UsbDevice device : usbManager.getDeviceList().values()) {
            if (matchedDevices.contains(device.getDeviceName())) continue;
            PortEntry entry = new PortEntry();
            entry.usbDevice = device;
            entry.usbPort = null;
            entry.label = "自动识别 " + device.getDeviceName()
                    + String.format(Locale.US, " [%04x:%04x]", device.getVendorId(), device.getProductId())
                    + (usbManager.hasPermission(device) ? "" : " (未授权)");
            ports.add(entry);
        }

        if (btAdapter != null && hasBtPermission()) {
            try {
                if (!btAdapter.isEnabled()) throw new SecurityException("蓝牙未开启");
                Set<BluetoothDevice> bonded = btAdapter.getBondedDevices();
                for (BluetoothDevice device : bonded) {
                    String name = device.getName();
                    PortEntry entry = new PortEntry();
                    entry.btDevice = device;
                    entry.label = "蓝牙 " + (TextUtils.isEmpty(name) ? device.getAddress() : name);
                    ports.add(entry);
                }
            } catch (SecurityException ignore) {
            }
        }

        portLabels.clear();
        for (PortEntry entry : ports) portLabels.add(entry.label);
        if (portLabels.isEmpty()) {
            portLabels.add(getString(R.string.msg_no_device));
        }

        int restore = -1;
        if (currentLabel != null) {
            for (int i = 0; i < ports.size(); i++) {
                if (ports.get(i).label.equals(currentLabel)) {
                    restore = i;
                    break;
                }
            }
        }
        portPos = restore;

        if (spPortDlg != null) {
            spPortDlg.setAdapter(simpleAdapter(portLabels.toArray(new String[0])));
            if (portPos >= 0) spPortDlg.setSelection(portPos);
        }
    }

    private static String chipName(UsbSerialDriver driver) {
        String simple = driver.getClass().getSimpleName();
        if (simple.startsWith("Ch34")) return "CH34x";
        if (simple.startsWith("Cp21")) return "CP210x";
        if (simple.startsWith("Ftdi")) return "FTDI";
        if (simple.startsWith("Prolific")) return "PL2303";
        if (simple.startsWith("CdcAcm")) return "CDC-ACM";
        return simple.replace("UsbSerialDriver", "").replace("SerialDriver", "");
    }

    private UsbSerialProber usbProber() {
        if (prober == null) {
            ProbeTable table = UsbSerialProber.getDefaultProbeTable();
            // 补齐内置表可能缺失的常见国产芯片：CH343 / CH9102 / CH9101
            addChip(table, 0x1A86, 0x55D4);
            addChip(table, 0x1A86, 0x55D3);
            addChip(table, 0x1A86, 0x55D2);
            prober = new UsbSerialProber(table);
        }
        return prober;
    }

    private static void addChip(ProbeTable table, int vid, int pid) {
        try {
            table.addProduct(vid, pid, Ch34xSerialDriver.class);
        } catch (Exception ignore) {
            // 已在默认表中
        }
    }

    private PortEntry selectedEntry() {
        if (portPos < 0 || portPos >= ports.size()) return null;
        return ports.get(portPos);
    }

    private String currentLabel() {
        PortEntry entry = selectedEntry();
        return entry == null ? "串口" : entry.label;
    }

    // ------------------------------------------------------------ 连接管理

    private void toggleConnect() {
        if (session.isConnected()) {
            stopTransfer();
            session.close();
            updateConnectedUi(false);
            toast(getString(R.string.msg_disconnected));
            return;
        }
        PortEntry entry = selectedEntry();
        if (entry == null) {
            toast(getString(R.string.msg_no_device));
            refreshPorts();
            return;
        }
        if (entry.isUsb()) {
            if (!usbManager.hasPermission(entry.usbDevice)) {
                pendingUsbEntry = entry;
                Intent intent = new Intent(ACTION_USB_PERMISSION);
                intent.setPackage(getPackageName());
                int flags = Build.VERSION.SDK_INT >= 31
                        ? android.app.PendingIntent.FLAG_MUTABLE
                        : 0;
                android.app.PendingIntent pi = android.app.PendingIntent.getBroadcast(
                        this, 0, intent, flags);
                usbManager.requestPermission(entry.usbDevice, pi);
                return;
            }
            doConnect(entry);
        } else {
            if (!hasBtPermission()) {
                if (Build.VERSION.SDK_INT >= 31) {
                    connectAfterBtGrant = true;
                    btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT);
                } else {
                    toast(getString(R.string.msg_permission_denied));
                }
                return;
            }
            doConnect(entry);
        }
    }

    private boolean hasBtPermission() {
        if (Build.VERSION.SDK_INT < 31) return true;
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void doConnect(final PortEntry entry) {
        tvState.setText(R.string.state_connecting);
        hint(getString(R.string.msg_connecting, entry.label));
        new Thread(() -> {
            Transport transport;
            try {
                if (entry.isUsb()) {
                    transport = new UsbTransport(usbManager, entry.usbDevice, entry.usbPort,
                            baudRate, dataBits, stopBits, parity, flowControl, dtrOn, rtsOn);
                } else {
                    transport = new BtTransport(entry.btDevice);
                }
                session.open(transport);
                ui.post(() -> {
                    if (session.isConnected()) {
                        updateConnectedUi(true);
                        hint(getString(R.string.hint_connected,
                                entry.label, baudRate));
                        term.appendNotice("[连接] " + entry.label + " @ " + baudRate
                                + " " + dataBits + parityLabel() + stopBits);
                        flushTerminal();
                    }
                });
            } catch (final Exception e) {
                String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                ui.post(() -> {
                    updateConnectedUi(false);
                    hint(getString(R.string.msg_connect_fail, msg));
                    term.appendNotice("[错误] 连接失败：" + msg);
                    flushTerminal();
                });
            }
        }, "serial-connect").start();
    }

    private String parityLabel() {
        switch (parity) {
            case 1:
                return "O";
            case 2:
                return "E";
            case 3:
                return "M";
            case 4:
                return "S";
            default:
                return "N";
        }
    }

    private void updateConnectedUi(boolean connected) {
        tvState.setText(connected ? R.string.state_connected : R.string.state_idle);
        if (!connected) {
            hint(R.string.hint_ready);
        }
    }

    /** 连接弹窗：端口选择、刷新、波特率，均不在主界面常驻。 */
    private void openConnectDialog() {
        View content = getLayoutInflater().inflate(R.layout.dialog_connect, null);
        spPortDlg = content.findViewById(R.id.spPortDlg);
        spBaudDlg = content.findViewById(R.id.spBaudDlg);
        ImageButton refreshDlg = content.findViewById(R.id.btnRefreshDlg);

        refreshPorts(false);
        spPortDlg.setAdapter(simpleAdapter(portLabels.toArray(new String[0])));
        if (portPos >= 0) spPortDlg.setSelection(portPos);
        spPortDlg.setOnItemSelectedListener(new SimpleSelectListener(pos -> portPos = pos));

        spBaudDlg.setAdapter(simpleAdapter(toStrings(BAUDS)));
        spBaudDlg.setSelection(baudIndex());
        spBaudDlg.setOnItemSelectedListener(new SimpleSelectListener(pos -> baudRate = BAUDS[pos]));

        refreshDlg.setOnClickListener(v -> {
            refreshPorts(true);
            spPortDlg.setAdapter(simpleAdapter(portLabels.toArray(new String[0])));
            if (portPos >= 0) spPortDlg.setSelection(portPos);
        });

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(R.string.menu_connect)
                .setView(content)
                .setPositiveButton(session.isConnected() ? R.string.disconnect : R.string.connect,
                        (d, w) -> toggleConnect())
                .setNegativeButton(R.string.dlg_cancel, null)
                .create();
        dlg.setOnDismissListener(d -> {
            spPortDlg = null;
            spBaudDlg = null;
        });
        dlg.show();
    }

    // ------------------------------------------------------------ 终端收发

    @Override
    public void onData(byte[] data, int len) {
        if (term.append(data, len)) flushTerminal();
    }

    @Override
    public void onStateChanged(boolean connected, String message) {
        if (!connected) {
            updateConnectedUi(false);
            term.appendNotice("[断开] " + message);
            flushTerminal();
            if (transferRunning) transferCancel = true;
        }
    }

    private void flushTerminal() {
        if (!flushPending) {
            flushPending = true;
            ui.postDelayed(flushRunnable, 50);
        }
    }

    /** 滚动到底部，但不通过 fullScroll 抢占输入框焦点。 */
    private void scrollTerminalToBottom() {
        svTerminal.post(() -> {
            View child = svTerminal.getChildAt(0);
            if (child != null) svTerminal.scrollTo(0, child.getHeight());
        });
    }

    private void sendInput() {
        String raw = etInput.getText().toString();
        byte[] payload;
        if (hexSend) {
            try {
                payload = parseHex(raw);
            } catch (IllegalArgumentException e) {
                toast("HEX 格式错误，示例：01 03 00 0A");
                return;
            }
        } else {
            payload = raw.getBytes(StandardCharsets.UTF_8);
        }
        if (sendPayload(payload)) {
            // 命令行风格：未开本地回显时，把刚发出的命令回显到终端历史，便于回看
            if (!localEcho && !TextUtils.isEmpty(raw)) {
                term.appendNotice(raw);
                flushTerminal();
            }
            etInput.setText("");
        }
    }

    private boolean sendPayload(byte[] payload) {
        if (!session.isConnected()) {
            toast(getString(R.string.msg_not_connected));
            return false;
        }
        if (transferRunning) {
            toast(getString(R.string.msg_need_stop));
            return false;
        }
        byte[] eol = eolBytes();
        byte[] all = new byte[payload.length + eol.length];
        System.arraycopy(payload, 0, all, 0, payload.length);
        System.arraycopy(eol, 0, all, payload.length, eol.length);
        return sendBytes(all, true);
    }

    private byte[] eolBytes() {
        switch (eolIndex) {
            case 0:
                return new byte[0];
            case 1:
                return new byte[]{0x0D};
            case 2:
                return new byte[]{0x0A};
            default:
                return new byte[]{0x0D, 0x0A};
        }
    }

    private boolean sendBytes(byte[] data, boolean echo) {
        if (!session.isConnected()) {
            toast(getString(R.string.msg_not_connected));
            return false;
        }
        try {
            session.write(data);
            if (localEcho && echo && data.length > 0) {
                term.append(data, data.length);
                flushTerminal();
            }
            return true;
        } catch (IOException e) {
            toast("发送失败：" + e.getMessage());
            return false;
        }
    }

    private static byte[] parseHex(String text) {
        StringBuilder digits = new StringBuilder();
        for (char c : text.toCharArray()) {
            if (Character.isWhitespace(c) || c == ',' || c == ':' || c == '-') continue;
            if (!isHexDigit(c)) throw new IllegalArgumentException("bad hex");
            digits.append(c);
        }
        if (digits.length() % 2 != 0) digits.insert(0, '0');
        byte[] out = new byte[digits.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(digits.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    // ------------------------------------------------------------ 设置

    private void showSettingsDialog() {
        View content = getLayoutInflater().inflate(R.layout.dialog_settings, null);
        Spinner spData = content.findViewById(R.id.spDataBits);
        Spinner spParity = content.findViewById(R.id.spParity);
        Spinner spStop = content.findViewById(R.id.spStopBits);
        Spinner spFlow = content.findViewById(R.id.spFlow);
        Spinner spBack = content.findViewById(R.id.spBackspace);
        Spinner spBlock = content.findViewById(R.id.spBlockSize);
        Spinner spEolDlg = content.findViewById(R.id.spEol);
        CheckBox cbEcho = content.findViewById(R.id.cbLocalEcho);
        CheckBox cbScroll = content.findViewById(R.id.cbAutoScroll);
        CheckBox cbHex = content.findViewById(R.id.cbHexSend);
        CheckBox cbDtr = content.findViewById(R.id.cbDtr);
        CheckBox cbRts = content.findViewById(R.id.cbRts);

        spData.setAdapter(simpleAdapter(DATA_BITS));
        spData.setSelection(dataBitsIndex());
        spParity.setAdapter(simpleAdapter(PARITIES));
        spParity.setSelection(parity);
        spStop.setAdapter(simpleAdapter(STOP_BITS));
        spStop.setSelection(stopBitsIndex());
        spFlow.setAdapter(simpleAdapter(FLOWS));
        spFlow.setSelection(flowControl);
        spBack.setAdapter(simpleAdapter(BACKSPACES));
        spBack.setSelection(backspaceByte == 0x08 ? 0 : 1);
        spBlock.setAdapter(simpleAdapter(BLOCK_LABELS));
        spBlock.setSelection(xferBlockSize == 128 ? 0 : 1);
        spEolDlg.setAdapter(simpleAdapter(EOL_LABELS));
        spEolDlg.setSelection(eolIndex);
        cbEcho.setChecked(localEcho);
        cbScroll.setChecked(autoScroll);
        cbHex.setChecked(hexSend);
        cbDtr.setChecked(dtrOn);
        cbRts.setChecked(rtsOn);

        new AlertDialog.Builder(this)
                .setTitle(R.string.dlg_settings_title)
                .setView(content)
                .setPositiveButton(R.string.dlg_ok, (d, w) -> {
                    dataBits = Integer.parseInt(DATA_BITS[spData.getSelectedItemPosition()]);
                    parity = spParity.getSelectedItemPosition();
                    stopBits = parseStopBits(STOP_BITS[spStop.getSelectedItemPosition()]);
                    flowControl = spFlow.getSelectedItemPosition();
                    backspaceByte = spBack.getSelectedItemPosition() == 0 ? 0x08 : 0x7F;
                    xferBlockSize = BLOCK_SIZES[spBlock.getSelectedItemPosition()];
                    eolIndex = spEolDlg.getSelectedItemPosition();
                    localEcho = cbEcho.isChecked();
                    autoScroll = cbScroll.isChecked();
                    hexSend = cbHex.isChecked();
                    dtrOn = cbDtr.isChecked();
                    rtsOn = cbRts.isChecked();
                    if (session.isConnected()) {
                        hint(getString(R.string.msg_connected, currentLabel())
                                + "，参数改动需重新连接生效");
                    }
                })
                .setNegativeButton(R.string.dlg_cancel, null)
                .show();
    }

    private int dataBitsIndex() {
        for (int i = 0; i < DATA_BITS.length; i++) {
            if (Integer.parseInt(DATA_BITS[i]) == dataBits) return i;
        }
        return 3;
    }

    private int stopBitsIndex() {
        if (stopBits == 1) return 0;
        if (stopBits == 2) return 2;
        return 0;
    }

    private static int parseStopBits(String label) {
        if ("1.5".equals(label)) return 3;
        if ("2".equals(label)) return 2;
        return 1;
    }

    // ------------------------------------------------------------ 文件传输

    private void pickFileForSend(boolean ymodem) {
        if (!session.isConnected()) {
            toast(getString(R.string.msg_not_connected));
            return;
        }
        if (transferRunning) {
            toast(getString(R.string.msg_transfer_running));
            return;
        }
        pendingProtocolYmodem = ymodem;
        openDocumentLauncher.launch(new String[]{"*/*"});
    }

    private boolean pendingProtocolYmodem = true;

    private void onFilePicked(Uri uri) {
        if (uri == null) return;
        final boolean ymodem = pendingProtocolYmodem;
        String name = queryDisplayName(uri);
        File cacheFile = new File(getCacheDir(), name == null ? "upload.bin" : name);
        try (InputStream in = getContentResolver().openInputStream(uri);
             FileOutputStream out = new FileOutputStream(cacheFile)) {
            if (in == null) throw new IOException("无法读取所选文件");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (IOException e) {
            toast("读取文件失败：" + e.getMessage());
            return;
        }
        startSend(cacheFile, ymodem);
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = cursor.getString(idx);
                    if (!TextUtils.isEmpty(name)) return name;
                }
            }
        } catch (Exception ignore) {
        }
        String last = uri.getLastPathSegment();
        return last == null ? "upload.bin" : last.replaceAll(".*/", "");
    }

    private File receiveDir() {
        File dir = getExternalFilesDir("ymodem");
        if (dir == null) dir = new File(getFilesDir(), "ymodem");
        return dir;
    }

    private void startSend(final File file, final boolean ymodem) {
        if (!session.isConnected()) {
            toast(getString(R.string.msg_not_connected));
            return;
        }
        if (transferRunning) {
            toast(getString(R.string.msg_transfer_running));
            return;
        }
        final ByteQueue queue = new ByteQueue();
        session.setSink(queue);
        transferRunning = true;
        transferCancel = false;
        showProgress(true, 0);
        term.appendNotice("[" + (ymodem ? "YMODEM" : "XMODEM") + "] 开始发送 " + file.getName()
                + "（" + file.length() + " 字节，包长 " + xferBlockSize + "）");
        flushTerminal();

        transferThread = new Thread(() -> {
            YModem.Result result;
            String error = null;
            try {
                YModem.Io io = new SerialIo(queue);
                YModem.Callback callback = transferCallback();
                if (ymodem) {
                    result = YModem.sendYModem(file, io, callback, xferBlockSize);
                } else {
                    result = YModem.sendXModem(file, io, callback, xferBlockSize);
                }
            } catch (Exception e) {
                result = null;
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            finishTransfer(result, error, false);
        }, "ymodem-send");
        transferThread.start();
    }

    private void startReceive(final boolean ymodem) {
        if (!session.isConnected()) {
            toast(getString(R.string.msg_not_connected));
            return;
        }
        if (transferRunning) {
            toast(getString(R.string.msg_transfer_running));
            return;
        }
        final File dir = receiveDir();
        if (!dir.exists() && !dir.mkdirs()) {
            toast("无法创建接收目录");
            return;
        }
        final ByteQueue queue = new ByteQueue();
        session.setSink(queue);
        transferRunning = true;
        transferCancel = false;
        showProgress(true, 0);
        term.appendNotice(ymodem
                ? "[YMODEM] 等待对端发送文件…（接收目录 " + dir.getAbsolutePath() + "）"
                : "[XMODEM] 等待对端发送文件…（接收目录 " + dir.getAbsolutePath() + "）");
        flushTerminal();
        hint(R.string.msg_recv_wait);

        transferThread = new Thread(() -> {
            YModem.Result result;
            String error = null;
            try {
                YModem.Io io = new SerialIo(queue);
                YModem.Callback callback = transferCallback();
                if (ymodem) {
                    result = YModem.receiveYModem(dir, io, callback);
                } else {
                    String name = "xmodem_"
                            + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())
                            + ".bin";
                    result = YModem.receiveXModem(dir, name, io, callback);
                }
            } catch (Exception e) {
                result = null;
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            finishTransfer(result, error, true);
        }, "ymodem-receive");
        transferThread.start();
    }

    private class SerialIo implements YModem.Io {
        private final ByteQueue queue;

        SerialIo(ByteQueue queue) {
            this.queue = queue;
        }

        @Override
        public int read(int timeoutMs) {
            try {
                return queue.read(timeoutMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            }
        }

        @Override
        public void write(byte[] data) throws Exception {
            session.write(data);
        }

        @Override
        public void purge() {
            queue.clear();
        }
    }

    private YModem.Callback transferCallback() {
        return new YModem.Callback() {
            @Override
            public void onProgress(String message, int percent) {
                ui.post(() -> {
                    tvProgress.setText(message);
                    pbTransfer.setProgress(Math.max(0, Math.min(100, percent)));
                    hint(message);
                });
            }

            @Override
            public boolean isCancelled() {
                return transferCancel || !session.isConnected();
            }
        };
    }

    private void finishTransfer(final YModem.Result result, final String error, final boolean receive) {
        session.clearSink();
        transferRunning = false;
        final File received = (result != null && result.success && receive)
                ? new File(receiveDir(), result.fileName) : null;

        ui.post(() -> {
            showProgress(false, 0);
            String text;
            if (error != null) {
                text = "[错误] 传输失败：" + error;
            } else if (result == null) {
                text = "[错误] 传输失败";
            } else if (result.success) {
                text = "[完成] " + (receive
                        ? ("接收 " + result.fileName + "，共 " + result.bytes + " 字节")
                        : ("发送 " + result.fileName + "，共 " + result.bytes + " 字节"));
            } else {
                text = "[失败] " + result.message;
            }
            term.appendNotice(text);
            flushTerminal();
            hint(text);

            if (received != null && received.exists()) {
                showReceivedDialog(received);
            }
        });
    }

    private void showReceivedDialog(final File file) {
        new AlertDialog.Builder(this)
                .setTitle("文件接收完成")
                .setMessage(file.getName() + "\n" + file.length() + " 字节\n\n"
                        + file.getAbsolutePath())
                .setPositiveButton(R.string.msg_share, (d, w) -> shareFile(file))
                .setNegativeButton(R.string.msg_done, null)
                .show();
    }

    private void shareFile(File file) {
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("application/octet-stream");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, getString(R.string.msg_share)));
        } catch (Exception e) {
            toast(getString(R.string.msg_share_fail) + ": " + e.getMessage());
        }
    }

    private void showProgress(boolean show, int percent) {
        boxProgress.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            pbTransfer.setProgress(percent);
            tvProgress.setText("");
        }
    }

    private void stopTransfer() {
        if (transferRunning) {
            transferCancel = true;
            hint(R.string.msg_cancelled);
        }
    }

    private void exportLog() {
        String text = term.getText();
        if (TextUtils.isEmpty(text.trim())) {
            toast(getString(R.string.msg_nothing_to_export));
            return;
        }
        // 弹出系统保存对话框，由用户选择保存位置与文件名
        String name = "term_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date()) + ".txt";
        createDocLauncher.launch(name);
    }

    private void writeLogToUri(Uri uri) {
        if (uri == null) return;
        String text = term.getText();
        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
            if (os == null) throw new IOException("无法打开所选保存位置");
            os.write(text.getBytes(StandardCharsets.UTF_8));
            String label = uri.getLastPathSegment() == null ? uri.toString() : uri.getLastPathSegment();
            toast(getString(R.string.msg_export_ok, label));
        } catch (IOException e) {
            toast("导出失败：" + e.getMessage());
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------ 生命周期

    @Override
    protected void onDestroy() {
        super.onDestroy();
        transferCancel = true;
        if (session != null) session.close();
        if (receiverRegistered) {
            try {
                unregisterReceiver(usbReceiver);
            } catch (Exception ignore) {
            }
        }
        ui.removeCallbacksAndMessages(null);
    }

    /** 简单的 Spinner 选择回调适配。 */
    private static class SimpleSelectListener implements android.widget.AdapterView.OnItemSelectedListener {
        interface OnPick {
            void onPick(int position);
        }

        private final OnPick onPick;
        private int last = -1;

        SimpleSelectListener(OnPick onPick) {
            this.onPick = onPick;
        }

        @Override
        public void onItemSelected(android.widget.AdapterView<?> parent, View view,
                                   int position, long id) {
            if (position == last) return;
            last = position;
            onPick.onPick(position);
        }

        @Override
        public void onNothingSelected(android.widget.AdapterView<?> parent) {
        }
    }
}
