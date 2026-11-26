package com.kicer.adbshell;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 两个页面：
 *   终端：上面多行输入 + 发送，下面显示结果。
 *         不带前缀走手机本地 shell，adb shell xxx 走车机。
 *   文件：车机文件浏览、上传、下载、重命名、删除。
 */
public class MainActivity extends Activity {

    private static final String PREFS = "conn";
    private static final String K_HOST = "host";
    private static final String K_PORT = "port";
    private static final String K_PATH = "path";
    private static final String K_AUTO = "autoConnect";
    private static final String K_CWD = "localCwd";
    private static final int REQ_PICK = 1001;

    private static final int C_TEXT = 0xFFE6EDF3;
    private static final int C_IDLE = 0xFF888888;
    private static final int C_GREEN = 0xFF07C160;
    private static final int C_OK = 0xFF3FB950;
    private static final int C_ERR = 0xFFF85149;

    // ---- 控件 ----
    private TextView connChip;
    private LinearLayout headerFiles;
    private LinearLayout headerTerminal;
    /** 长按选中的行，-1 表示没有 */
    private int selectedPos = -1;
    private LinearLayout pageTerminal;
    private LinearLayout pageFiles;
    private EditText cmd;
    private TextView output;
    private ScrollView scroll;
    private HorizontalScrollView crumbBar;
    private LinearLayout crumb;
    private ListView fileList;
    private TextView fileMsg;
    private LinearLayout tabTerminal;
    private LinearLayout tabFiles;
    private ImageView tabTerminalIcon;
    private TextView tabTerminalLabel;
    private ImageView tabFilesIcon;
    private TextView tabFilesLabel;

    // ---- 状态 ----
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String host = "192.168.43.25";
    private int port = 5555;
    private int connState;              // 0 未知 / 1 成功 / -1 失败
    private boolean busy;

    private String currentPath = "/sdcard/Download";
    private String localCwd = "/sdcard/Download";
    private final List<AdbClient.Entry> entries = new ArrayList<AdbClient.Entry>();
    private FileAdapter adapter;

    private final ArrayDeque<String> queue = new ArrayDeque<String>();
    private boolean draining;

    private String pendingPushRemote;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);

        connChip = findViewById(R.id.connChip);
        headerFiles = findViewById(R.id.headerFiles);
        headerTerminal = findViewById(R.id.headerTerminal);
        pageTerminal = findViewById(R.id.pageTerminal);
        pageFiles = findViewById(R.id.pageFiles);
        cmd = findViewById(R.id.cmd);
        output = findViewById(R.id.output);
        scroll = findViewById(R.id.scroll);
        crumbBar = findViewById(R.id.crumbBar);
        crumb = findViewById(R.id.crumb);
        fileList = findViewById(R.id.fileList);
        fileMsg = findViewById(R.id.fileMsg);
        tabTerminal = findViewById(R.id.tabTerminal);
        tabFiles = findViewById(R.id.tabFiles);
        tabTerminalIcon = findViewById(R.id.tabTerminalIcon);
        tabTerminalLabel = findViewById(R.id.tabTerminalLabel);
        tabFilesIcon = findViewById(R.id.tabFilesIcon);
        tabFilesLabel = findViewById(R.id.tabFilesLabel);

        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        host = sp.getString(K_HOST, "192.168.43.25");
        port = sp.getInt(K_PORT, 5555);
        currentPath = sp.getString(K_PATH, "/sdcard/Download");
        localCwd = sp.getString(K_CWD, "/sdcard/Download");
        updateChip();

        connChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showConnDialog();
            }
        });

        findViewById(R.id.clear).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                output.setText("");
            }
        });

        findViewById(R.id.send).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                submit();
            }
        });

        tabTerminal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTab(true);
            }
        });
        tabFiles.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTab(false);
            }
        });

        adapter = new FileAdapter();
        fileList.setAdapter(adapter);

        fileList.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                AdbClient.Entry e = entries.get(pos);
                if (e.dir) {
                    loadDir(join(currentPath, e.name));
                } else {
                    toast("长按文件可以下载 / 重命名 / 删除");
                }
            }
        });

        fileList.setOnItemLongClickListener(new android.widget.AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                final AdbClient.Entry e = entries.get(pos);
                final String full = join(currentPath, e.name);
                // 长按选中该行
                selectedPos = pos;
                adapter.notifyDataSetChanged();

                final String[] items = e.dir
                        ? new String[]{"重命名", "删除", "复制路径"}
                        : new String[]{"下载", "重命名", "删除", "复制路径"};
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(e.name)
                        .setItems(items, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                String a = items[which];
                                if ("下载".equals(a)) {
                                    download(full, e.name);

                                } else if ("重命名".equals(a)) {
                                    renameDialog(e.name, full);
                                } else if ("删除".equals(a)) {
                                    deleteDialog(e.name, full);
                                } else {
                                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                                    if (cm != null) {
                                        cm.setPrimaryClip(android.content.ClipData.newPlainText("path", full));
                                        toast("已复制 " + full);
                                    }
                                }
                            }
                        })
                        .setOnDismissListener(new DialogInterface.OnDismissListener() {
                            @Override
                            public void onDismiss(DialogInterface d) {
                                selectedPos = -1;
                                adapter.notifyDataSetChanged();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
                return true;
            }
        });

        findViewById(R.id.upload).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pendingPushRemote = currentPath.endsWith("/") ? currentPath : currentPath + "/";
                pickFile();
            }
        });

        showTab(true);
        checkStoragePermission();

        // 有历史记录才自动连；首次进入不连，只预填地址
        if (sp.getBoolean(K_AUTO, false)) {
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    runRemote("id", new Runnable() {
                        @Override
                        public void run() {
                        }
                    });
                }
            }, 700);
        }
    }

    // ==================== 连接 ====================

    private void updateChip() {
        connChip.setText("● " + host + ":" + port);
        connChip.setTextColor(connState == 1 ? C_OK : (connState == -1 ? C_ERR : C_IDLE));
    }

    private void showConnDialog() {
        View v = getLayoutInflater().inflate(R.layout.dialog_conn, null);
        final EditText dh = v.findViewById(R.id.dHost);
        final EditText dp = v.findViewById(R.id.dPort);
        dh.setText(host);
        dp.setText(String.valueOf(port));

        new AlertDialog.Builder(this)
                .setTitle("连接车机")
                .setView(v)
                .setPositiveButton("保存并测试", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        host = dh.getText().toString().trim();
                        try {
                            port = Integer.parseInt(dp.getText().toString().trim());
                        } catch (Throwable t) {
                            port = 5555;
                        }
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                                .putString(K_HOST, host).putInt(K_PORT, port).apply();
                        connState = 0;
                        updateChip();
                        showTab(true);
                        runRemote("id", new Runnable() {
                            @Override
                            public void run() {
                            }
                        });
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** MANAGE_EXTERNAL_STORAGE 不会自动弹，只能引导去系统设置开。 */
    private void checkStoragePermission() {
        if (Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("需要「所有文件访问权限」")
                .setMessage("本地命令默认在 /sdcard/Download 下执行，需要这个权限。\n"
                        + "没开的话只能访问 app 自己的目录。")
                .setPositiveButton("去设置", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        try {
                            startActivity(new Intent(
                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (Throwable t) {
                            toast("请到 设置 → 应用 → 特殊权限 里手动打开");
                        }
                    }
                })
                .setNegativeButton("稍后", null)
                .show();
    }

    // ==================== Tab ====================

    private void showTab(boolean terminal) {
        pageTerminal.setVisibility(terminal ? View.VISIBLE : View.GONE);
        pageFiles.setVisibility(terminal ? View.GONE : View.VISIBLE);
        headerFiles.setVisibility(terminal ? View.GONE : View.VISIBLE);
        headerTerminal.setVisibility(terminal ? View.VISIBLE : View.GONE);
        crumbBar.setVisibility(terminal ? View.GONE : View.VISIBLE);

        tabTerminalIcon.setColorFilter(terminal ? C_GREEN : C_IDLE);
        tabTerminalLabel.setTextColor(terminal ? C_GREEN : C_IDLE);
        tabFilesIcon.setColorFilter(terminal ? C_IDLE : C_GREEN);
        tabFilesLabel.setTextColor(terminal ? C_IDLE : C_GREEN);

        if (!terminal) {
            loadDir(currentPath);
        }
    }

    // ==================== 终端：提交与分发 ====================

    private void submit() {
        String text = cmd.getText().toString();
        if (TextUtils.isEmpty(text.trim())) {
            return;
        }
        cmd.setText("");
        for (String line : text.split("\n")) {
            String l = line.trim();
            if (!l.isEmpty()) {
                queue.add(l);
            }
        }
        drain();
    }

    private void drain() {
        if (draining) {
            return;
        }
        final String next = queue.poll();
        if (next == null) {
            return;
        }
        draining = true;
        dispatch(next, new Runnable() {
            @Override
            public void run() {
                draining = false;
                drain();
            }
        });
    }

    private void dispatch(String raw, final Runnable done) {
        if (raw.equals("adb")) {
            appendLine("用法：");
            appendLine("  adb shell <命令>        在车机上执行");
            appendLine("  adb push <本地> <路径>  上传文件");
            appendLine("  adb pull <车机文件>     下载文件");
            appendLine("  adb devices             显示设备");
            appendLine("不带 adb 前缀的命令在手机本地执行。");
            done.run();
            return;
        }
        if (!raw.startsWith("adb ")) {
            runLocal(raw, done);
            return;
        }

        String c = raw.substring(4).trim();
        if (c.equals("shell")) {
            toast("用法：adb shell <命令>，例如 adb shell id");
            done.run();
        } else if (c.startsWith("shell ")) {
            String inner = c.substring(6).trim();
            // adb shell "xxx" 这种整体带双引号的，先剥掉外层引号再发
            if (inner.length() >= 2 && inner.startsWith("\"") && inner.endsWith("\"")) {
                inner = inner.substring(1, inner.length() - 1).trim();
            }
            if (inner.isEmpty()) {
                toast("adb shell 后面要跟命令");
                done.run();
                return;
            }
            runRemote(inner, done);
        } else if (c.startsWith("push ")) {
            String[] parts = c.substring(5).trim().split("\\s+");
            if (parts.length < 2) {
                toast("用法：adb push <本地文件> <车机路径>");
                done.run();
                return;
            }
            pendingPushRemote = parts[parts.length - 1];
            appendLine("$ " + raw);
            appendLine("选择要上传的文件…");
            pickFile();
            done.run();
        } else if (c.startsWith("pull ")) {
            String[] parts = c.substring(5).trim().split("\\s+");
            if (parts.length < 1) {
                toast("用法：adb pull <车机文件>");
                done.run();
                return;
            }
            appendLine("$ " + raw);
            download(parts[0], nameOf(parts[0]));
            done.run();
        } else if (c.equals("devices")) {
            appendLine("$ adb devices");
            appendLine("List of devices attached");
            appendLine(host + ":" + port + "\tdevice");
            done.run();
        } else {
            toast("不支持的 adb 子命令");
            done.run();
        }
    }

    // ==================== 本地 shell ====================

    private void runLocal(final String command, final Runnable done) {
        String c0 = command.trim();
        if (c0.equals("cd") || c0.startsWith("cd ")) {
            String p = c0.length() > 2 ? c0.substring(3).trim() : "/sdcard";
            File f = new File(p);
            if (!f.isAbsolute()) {
                f = new File(localCwd, p);
            }
            if (f.isDirectory()) {
                // 用 absolutePath：canonicalPath 会把 /sdcard 解析成 /storage/emulated/0
                localCwd = f.getAbsolutePath();
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString(K_CWD, localCwd).apply();
                appendLine("$ cd " + p);
                appendLine(localCwd);
            } else {
                appendLine("$ " + command);
                appendLine("cd: 目录不存在: " + p);
            }
            done.run();
            return;
        }

        appendLine(localCwd + " $ " + command);
        io.execute(new Runnable() {
            @Override
            public void run() {
                Process p = null;
                try {
                    ProcessBuilder pb = new ProcessBuilder("sh", "-c",
                            "cd " + localCwd + " && " + command);
                    pb.redirectErrorStream(true);
                    p = pb.start();
                    BufferedReader r = new BufferedReader(
                            new InputStreamReader(p.getInputStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = r.readLine()) != null) {
                        sb.append(line).append("\n");
                    }
                    final String text = sb.toString();
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (text.length() > 0) {
                                append(text);
                            }
                        }
                    });
                    if (!p.waitFor(30, TimeUnit.SECONDS)) {
                        p.destroy();
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                appendLine("[已终止：超过 30 秒]");
                            }
                        });
                    }
                } catch (Throwable t) {
                    final String msg = t.getClass().getSimpleName() + ": " + t.getMessage();
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            appendLine("[错误] " + msg);
                        }
                    });
                } finally {
                    if (p != null) {
                        p.destroy();
                    }
                    ui.post(done);
                }
            }
        });
    }

    // ==================== 车机 shell ====================

    private void runRemote(final String command, final Runnable done) {
        if (busy) {
            toast("上一条车机命令还在执行");
            done.run();
            return;
        }
        busy = true;
        appendLine("$ adb shell " + command);

        io.execute(new Runnable() {
            @Override
            public void run() {
                AdbClient.exec(MainActivity.this, host, port, command, new AdbClient.Listener() {
                    @Override
                    public void onData(final String text) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                append(text);
                            }
                        });
                    }

                    @Override
                    public void onDone(final String error) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                busy = false;
                                if (error != null) {
                                    connState = -1;
                                    appendLine("[错误] " + error);
                                } else {
                                    connState = 1;
                                }
                                updateChip();
                                done.run();
                            }
                        });
                    }
                });
            }
        });
    }

    // ==================== 输出 ====================

    private void appendLine(String line) {
        CharSequence cur = output.getText();
        if (cur.length() > 0 && cur.charAt(cur.length() - 1) != '\n') {
            output.append("\n");
        }
        output.append(line + "\n");
        scrollDown();
    }

    private void append(String s) {
        output.append(s);
        scrollDown();
    }

    private void scrollDown() {
        scroll.postDelayed(new Runnable() {
            @Override
            public void run() {
                scroll.fullScroll(View.FOCUS_DOWN);
            }
        }, 60);
    }

    // ==================== 文件 ====================

    private void loadDir(final String path) {
        fileMsg.setText("读取 " + path + " …");
        io.execute(new Runnable() {
            @Override
            public void run() {
                AdbClient.list(MainActivity.this, host, port, path, new AdbClient.ListResult() {
                    @Override
                    public void onResult(final List<AdbClient.Entry> list, final String error) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (error != null) {
                                    connState = -1;
                                    updateChip();
                                    fileMsg.setText("失败：" + error);
                                    return;
                                }
                                connState = 1;
                                updateChip();
                                currentPath = path;
                                updateCrumb(path);
                                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                                        .putString(K_PATH, path).apply();
                                entries.clear();
                                if (list != null) {
                                    entries.addAll(list);
                                }
                                adapter.notifyDataSetChanged();
                                fileMsg.setText("");
                            }
                        });
                    }
                });
            }
        });
    }

    private void download(final String remote, final String name) {
        fileMsg.setText("下载 " + name + " …");
        io.execute(new Runnable() {
            @Override
            public void run() {
                File tmp = new File(getCacheDir(), "pull_" + System.currentTimeMillis());
                AdbClient.pull(MainActivity.this, host, port, remote, tmp, new AdbClient.Progress() {
                    @Override
                    public void onProgress(final long done, long total) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                fileMsg.setText("下载 " + name + "  " + human(done));
                            }
                        });
                    }

                    @Override
                    public void onDone(final String error) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (error != null) {
                                    fileMsg.setText("下载失败：" + error);
                                    return;
                                }
                                String where = saveToDownloads(tmp, name);
                                tmp.delete();
                                fileMsg.setText(where);
                            }
                        });
                    }
                });
            }
        });
    }

    private String saveToDownloads(File src, String name) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
                Uri uri = getContentResolver()
                        .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) {
                    return "保存失败：无法创建 Download 条目";
                }
                OutputStream os = getContentResolver().openOutputStream(uri);
                FileInputStream is = new FileInputStream(src);
                copy(is, os);
                is.close();
                os.close();
                return "已保存到 Download/" + name;
            }
            File dst = new File(getExternalFilesDir(null), name);
            FileInputStream is = new FileInputStream(src);
            FileOutputStream os = new FileOutputStream(dst);
            copy(is, os);
            is.close();
            os.close();
            return "已保存到 " + dst.getAbsolutePath();
        } catch (Throwable t) {
            return "保存失败：" + t;
        }
    }

    private void renameDialog(final String oldName, final String fullPath) {
        final EditText input = new EditText(this);
        input.setText(oldName);
        input.setSelection(oldName.length());
        new AlertDialog.Builder(this)
                .setTitle("重命名")
                .setView(input)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String nn = input.getText().toString().trim();
                        if (nn.isEmpty() || nn.equals(oldName)) {
                            return;
                        }
                        remoteExec("mv '" + fullPath + "' '" + join(parentOf(fullPath), nn) + "'",
                                "已重命名为 " + nn);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void deleteDialog(final String name, final String fullPath) {
        new AlertDialog.Builder(this)
                .setTitle("删除")
                .setMessage("确定删除 " + name + " ？此操作不可撤销。")
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        remoteExec("rm -rf '" + fullPath + "'", "已删除 " + name);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void remoteExec(final String command, final String okMsg) {
        fileMsg.setText("执行中…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                AdbClient.exec(MainActivity.this, host, port, command, new AdbClient.Listener() {
                    @Override
                    public void onData(String text) {
                    }

                    @Override
                    public void onDone(final String error) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (error != null) {
                                    fileMsg.setText("失败：" + error);
                                } else {
                                    fileMsg.setText(okMsg);
                                    loadDir(currentPath);
                                }
                            }
                        });
                    }
                });
            }
        });
    }

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Throwable t) {
            toast("手机没有文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        final Uri uri = data.getData();
        final String name = queryName(uri);
        if (pendingPushRemote != null) {
            String remote = pendingPushRemote;
            if (remote.endsWith("/")) {
                remote = remote + name;
            }
            upload(uri, name, remote);
        } else {
            upload(uri, name, join(currentPath, name));
        }
    }

    private String queryName(Uri uri) {
        String name = null;
        try {
            android.database.Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (c.moveToFirst() && idx >= 0) {
                    name = c.getString(idx);
                }
                c.close();
            }
        } catch (Throwable ignore) {
        }
        return name == null ? ("upload_" + System.currentTimeMillis()) : name;
    }

    private void upload(final Uri uri, final String name, final String remote) {
        fileMsg.setText("上传 " + name + " …");
        io.execute(new Runnable() {
            @Override
            public void run() {
                File tmp = new File(getCacheDir(), "push_" + System.currentTimeMillis());
                try {
                    InputStream is = getContentResolver().openInputStream(uri);
                    FileOutputStream os = new FileOutputStream(tmp);
                    copy(is, os);
                    is.close();
                    os.close();
                } catch (Throwable t) {
                    final String msg = "读取本地文件失败：" + t;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            fileMsg.setText(msg);
                        }
                    });
                    return;
                }

                AdbClient.push(MainActivity.this, host, port, tmp, remote, new AdbClient.Progress() {
                    @Override
                    public void onProgress(final long done, final long total) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                fileMsg.setText("上传 " + human(done)
                                        + (total > 0 ? " / " + human(total) : ""));
                            }
                        });
                    }

                    @Override
                    public void onDone(final String error) {
                        tmp.delete();
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (error != null) {
                                    fileMsg.setText("上传失败：" + error);
                                } else {
                                    fileMsg.setText("已上传到 " + remote);
                                    loadDir(currentPath);
                                }
                            }
                        });
                    }
                });
            }
        });
    }

    // ==================== 面包屑 ====================

    private void updateCrumb(String path) {
        if (crumb == null) {
            return;
        }
        crumb.removeAllViews();
        addCrumb("/", "/", false);
        String[] parts = path.split("/");
        StringBuilder acc = new StringBuilder();
        boolean first = true;
        for (String p : parts) {
            if (p.isEmpty()) {
                continue;
            }
            acc.append("/").append(p);
            addCrumb(p, acc.toString(), !first);
            first = false;
        }
    }

    private void addCrumb(String text, final String path, boolean withSep) {
        if (withSep) {
            TextView sep = new TextView(this);
            sep.setText("/");
            sep.setTextColor(0xFFCCCCCC);
            sep.setTextSize(12);
            crumb.addView(sep);
        }
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(0xFF576B95);
        t.setTextSize(12);
        t.setTypeface(Typeface.MONOSPACE);
        int pad = dp(6);
        t.setPadding(pad, pad, pad, pad);
        t.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                loadDir(path);
            }
        });
        crumb.addView(t);
    }

    // ==================== 适配器 / 工具 ====================

    private class FileAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return entries.size();
        }

        @Override
        public Object getItem(int i) {
            return entries.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public View getView(int i, View convert, ViewGroup parent) {
            View v = convert;
            if (v == null) {
                v = getLayoutInflater().inflate(R.layout.item_file, parent, false);
            }
            AdbClient.Entry e = entries.get(i);
            ImageView icon = v.findViewById(R.id.itemIcon);
            TextView name = v.findViewById(R.id.itemName);
            TextView info = v.findViewById(R.id.itemInfo);
            if (e.link) {
                icon.setImageResource(R.drawable.ic_link);
                icon.setColorFilter(0xFF8250DF);
                name.setTextColor(0xFF8250DF);
            } else if (e.dir) {
                icon.setImageResource(R.drawable.ic_folder);
                icon.setColorFilter(0xFF576B95);
                name.setTextColor(0xFF576B95);
            } else {
                icon.setImageResource(R.drawable.ic_file);
                icon.setColorFilter(0xFF999999);
                name.setTextColor(0xFF191919);
            }
            v.setBackgroundColor(i == selectedPos ? 0xFFD6E4F5 : 0xFFEDEDED);
            name.setText(e.dir ? (e.name + "/") : e.name);
            info.setText(e.dir ? "" : human(e.size));
            return v;
        }
    }

    private static void copy(InputStream is, OutputStream os) throws Exception {
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) {
            os.write(buf, 0, n);
        }
    }

    private static String human(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format("%.1f KB", n / 1024.0);
        if (n < 1024L * 1024 * 1024) return String.format("%.1f MB", n / 1048576.0);
        return String.format("%.2f GB", n / 1073741824.0);
    }

    private static String join(String base, String name) {
        return base.endsWith("/") ? base + name : base + "/" + name;
    }

    private static String parentOf(String p) {
        if (p == null || p.length() <= 1) return "/";
        int i = p.lastIndexOf('/');
        return i <= 0 ? "/" : p.substring(0, i);
    }

    private static String nameOf(String p) {
        int i = p.lastIndexOf('/');
        return i >= 0 && i < p.length() - 1 ? p.substring(i + 1) : p;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
