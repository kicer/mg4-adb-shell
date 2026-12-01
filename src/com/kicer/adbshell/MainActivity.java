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
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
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

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 三个页面：
 *   终端：上面多行输入 + 发送，下面显示结果。
 *         不带前缀走手机本地 shell，adb shell xxx 走车机，$ 开头是 App 内置命令。
 *   文件：车机文件测览、上传、下载、重命名、删除。
 *   批量：保存多组命令，长按执行，逐条送入终端。
 */
public class MainActivity extends Activity {

    private static final String PREFS = "conn";
    private static final String K_HOST = "host";
    private static final String K_PORT = "port";
    private static final String K_PATH = "path";
    private static final String K_AUTO = "autoConnect";
    private static final String K_CWD = "localCwd";
    private static final int REQ_PICK = 1001;

    private static final int TAB_TERMINAL = 0;
    private static final int TAB_FILES = 1;
    private static final int TAB_BATCH = 2;

    private static final String K_GROUPS = "groups";

    private static final int C_TEXT = 0xFFE6EDF3;
    private static final int C_IDLE = 0xFF888888;
    private static final int C_GREEN = 0xFF07C160;
    private static final int C_OK = 0xFF3FB950;
    private static final int C_ERR = 0xFFF85149;
    // 亮色背景上用的：错误 / 通过 / 停止
    private static final int C_RED = 0xFFCF222E;
    private static final int C_GREEN_OK = 0xFF1A7F37;
    private static final int C_ORANGE = 0xFF9A6700;

    // ---- 控件 ----
    private TextView connChip;
    private LinearLayout headerFiles;
    private LinearLayout headerTerminal;
    /** 长按选中的行，-1 表示没有 */
    private int selectedPos = -1;
    private LinearLayout pageTerminal;
    private LinearLayout pageFiles;
    private EditText cmd;
    private TextView send;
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

    // 批量
    private LinearLayout pageBatch;
    private LinearLayout headerBatch;
    private ListView batchList;
    private TextView batchMsg;
    private LinearLayout tabBatch;
    private ImageView tabBatchIcon;
    private TextView tabBatchLabel;
    private final List<CommandGroup> groups = new ArrayList<CommandGroup>();
    private BatchAdapter batchAdapter;

    // ---- 状态 ----
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** 远程命令成功标记：命令末尾接 && echo __OK__，收到它才算真成功 */
    private static final String OK_MARK = "__OK__";

    private String host = "192.168.43.25";
    private int port = 5555;
    private int connState;              // 0 未知 / 1 成功 / -1 失败
    private boolean busy;
    /** 批量执行中：输入框锁住，发送按钮变停止 */
    private boolean running;
    /** 点停止时置位，$wait 和队列都靠它及时退出 */
    private volatile boolean stopRequested;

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
        send = findViewById(R.id.send);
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
        pageBatch = findViewById(R.id.pageBatch);
        headerBatch = findViewById(R.id.headerBatch);
        batchList = findViewById(R.id.batchList);
        batchMsg = findViewById(R.id.batchMsg);
        tabBatch = findViewById(R.id.tabBatch);
        tabBatchIcon = findViewById(R.id.tabBatchIcon);
        tabBatchLabel = findViewById(R.id.tabBatchLabel);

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

        send.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (running) {
                    stopBatch();
                } else {
                    submit();
                }
            }
        });

        tabTerminal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTab(TAB_TERMINAL);
            }
        });
        tabFiles.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTab(TAB_FILES);
            }
        });
        tabBatch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTab(TAB_BATCH);
            }
        });
        findViewById(R.id.batchAdd).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showGroupDialog(-1);
            }
        });

        adapter = new FileAdapter();
        fileList.setAdapter(adapter);

        batchAdapter = new BatchAdapter();
        batchList.setAdapter(batchAdapter);
        loadGroups();

        batchList.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                showGroupDialog(pos);
            }
        });

        batchList.setOnItemLongClickListener(new android.widget.AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(android.widget.AdapterView<?> p, View v, int pos, long id) {
                groupMenu(pos);
                return true;
            }
        });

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

        showTab(TAB_TERMINAL);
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
                        showTab(TAB_TERMINAL);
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

    private void showTab(int which) {
        pageTerminal.setVisibility(which == TAB_TERMINAL ? View.VISIBLE : View.GONE);
        pageFiles.setVisibility(which == TAB_FILES ? View.VISIBLE : View.GONE);
        pageBatch.setVisibility(which == TAB_BATCH ? View.VISIBLE : View.GONE);
        headerTerminal.setVisibility(which == TAB_TERMINAL ? View.VISIBLE : View.GONE);
        headerFiles.setVisibility(which == TAB_FILES ? View.VISIBLE : View.GONE);
        headerBatch.setVisibility(which == TAB_BATCH ? View.VISIBLE : View.GONE);
        crumbBar.setVisibility(which == TAB_FILES ? View.VISIBLE : View.GONE);

        tabTerminalIcon.setColorFilter(which == TAB_TERMINAL ? C_GREEN : C_IDLE);
        tabTerminalLabel.setTextColor(which == TAB_TERMINAL ? C_GREEN : C_IDLE);
        tabFilesIcon.setColorFilter(which == TAB_FILES ? C_GREEN : C_IDLE);
        tabFilesLabel.setTextColor(which == TAB_FILES ? C_GREEN : C_IDLE);
        tabBatchIcon.setColorFilter(which == TAB_BATCH ? C_GREEN : C_IDLE);
        tabBatchLabel.setTextColor(which == TAB_BATCH ? C_GREEN : C_IDLE);

        if (which == TAB_FILES) {
            loadDir(currentPath);
        } else if (which == TAB_BATCH) {
            updateBatchMsg();
        }
    }

    // ==================== 批量：命令组 ====================

    /** 一个命令组：名字 + 若干行（命令行和 # 注释都存，执行时再过滤）。 */
    private static class CommandGroup {
        String name;
        final List<String> cmds = new ArrayList<String>();

        CommandGroup(String n) {
            name = n;
        }

        /** 实际要执行的命令，注释和空行跳过。 */
        List<String> execLines() {
            List<String> out = new ArrayList<String>();
            for (String c : cmds) {
                String t = c.trim();
                if (!t.isEmpty() && !t.startsWith("#")) {
                    out.add(t);
                }
            }
            return out;
        }
    }

    private void updateBatchMsg() {
        batchMsg.setText(groups.isEmpty()
                ? "还没有命令组，点右上角 + 新建"
                : "共 " + groups.size() + " 组 · 长按选择执行");
    }

    private void loadGroups() {
        String s = getSharedPreferences(PREFS, MODE_PRIVATE).getString(K_GROUPS, null);
        if (s != null) {
            try {
                JSONArray arr = new JSONArray(s);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    CommandGroup g = new CommandGroup(o.optString("name", "未命名"));
                    JSONArray cs = o.optJSONArray("cmds");
                    if (cs != null) {
                        for (int j = 0; j < cs.length(); j++) {
                            g.cmds.add(cs.getString(j));
                        }
                    }
                    groups.add(g);
                }
            } catch (Throwable t) {
                groups.clear();
            }
        }
        applyPreset();
        batchAdapter.notifyDataSetChanged();
    }

    /**
     * 预置条目来自 assets/preset.txt：第一个非注释行是组名，其余每行一条命令。
     * 每次启动用文件内容覆盖同名那条，改命令只改文件。
     */
    private void applyPreset() {
        List<CommandGroup> presets = readPresetAssets();
        if (presets.isEmpty()) {
            return;
        }
        int pos = 0;
        for (CommandGroup preset : presets) {
            if (preset.cmds.isEmpty()) {
                continue;
            }
            for (int i = groups.size() - 1; i >= 0; i--) {
                if (preset.name.equals(groups.get(i).name)) {
                    groups.remove(i);
                }
            }
            groups.add(pos++, preset);
        }
        saveGroups();
    }

    /** 解析 assets/preset.txt：以 [组名] 开头，其后每行一条命令，支持多组。 */
    private List<CommandGroup> readPresetAssets() {
        List<CommandGroup> out = new ArrayList<CommandGroup>();
        try {
            InputStream is = getAssets().open("preset.txt");
            BufferedReader r = new BufferedReader(new InputStreamReader(is, "UTF-8"));
            String line;
            CommandGroup cur = null;
            while ((line = r.readLine()) != null) {
                String l = line.trim();
                if (l.isEmpty()) {
                    continue;
                }
                if (l.startsWith("[") && l.endsWith("]")) {
                    cur = new CommandGroup(l.substring(1, l.length() - 1).trim());
                    out.add(cur);
                } else if (cur != null) {
                    // 注释也存下来，编辑时才看得到；文件头的注释不属于任何组，会被丢掉
                    cur.cmds.add(l);
                }
            }
            r.close();
        } catch (Throwable ignore) {
        }
        return out;
    }

    private void saveGroups() {
        try {
            JSONArray arr = new JSONArray();
            for (CommandGroup g : groups) {
                JSONObject o = new JSONObject();
                o.put("name", g.name);
                JSONArray cs = new JSONArray();
                for (String c : g.cmds) {
                    cs.put(c);
                }
                o.put("cmds", cs);
                arr.put(o);
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString(K_GROUPS, arr.toString()).apply();
        } catch (Throwable ignore) {
        }
    }

    /** 长按卡片的菜单。 */
    private void groupMenu(final int index) {
        final CommandGroup g = groups.get(index);
        final String[] items = {"执行", "编辑", "删除", "复制全部命令"};
        new AlertDialog.Builder(this)
                .setTitle(g.name)
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            execGroup(index);
                        } else if (which == 1) {
                            showGroupDialog(index);
                        } else if (which == 2) {
                            deleteGroup(index);
                        } else {
                            StringBuilder sb = new StringBuilder();
                            for (String c : g.cmds) {
                                if (sb.length() > 0) {
                                    sb.append("\n");
                                }
                                sb.append(c);
                            }
                            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("cmds", sb.toString()));
                                toast("已复制 " + g.cmds.size() + " 条命令");
                            }
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void deleteGroup(final int index) {
        new AlertDialog.Builder(this)
                .setTitle("删除")
                .setMessage("确定删除「" + groups.get(index).name + "」？")
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        groups.remove(index);
                        saveGroups();
                        batchAdapter.notifyDataSetChanged();
                        updateBatchMsg();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 依次执行：注释跳过，剩下的塞进队列，复用终端的串行分发。 */
    private void execGroup(int index) {
        CommandGroup g = groups.get(index);
        List<String> todo = g.execLines();
        if (todo.isEmpty()) {
            toast("这组没有命令");
            return;
        }
        if (running) {
            toast("还在执行，先点停止");
            return;
        }
        showTab(TAB_TERMINAL);
        queue.clear();
        stopRequested = false;
        setRunning(true);
        appendLine("──── " + g.name + "（" + todo.size() + " 条）────", C_GREEN);
        for (String c : todo) {
            queue.add(c);
        }
        drain();
    }

    private void showGroupDialog(final int editIndex) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        box.setPadding(pad, dp(4), pad, 0);

        final EditText nameEt = new EditText(this);
        nameEt.setHint("名称，例如：安装 ovDash HUD");
        nameEt.setTextSize(13.5f);
        nameEt.setSingleLine(true);
        box.addView(nameEt);

        final LineNumberEditText cmdEt = new LineNumberEditText(this, null);
        cmdEt.setHint("每行一条命令，以 # 开头的行是注释，执行时跳过\n$ 开头是 App 内置命令，目前支持 $wget <url> <保存路径>");
        cmdEt.setTextSize(12.5f);
        cmdEt.setTypeface(Typeface.MONOSPACE);
        cmdEt.setMinLines(6);
        cmdEt.setMaxLines(12);
        cmdEt.setGravity(Gravity.TOP | Gravity.START);
        cmdEt.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        box.addView(cmdEt);

        if (editIndex >= 0 && editIndex < groups.size()) {
            CommandGroup g = groups.get(editIndex);
            nameEt.setText(g.name);
            StringBuilder sb = new StringBuilder();
            for (String c : g.cmds) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append(c);
            }
            cmdEt.setText(sb.toString());
        }

        new AlertDialog.Builder(this)
                .setTitle(editIndex >= 0 ? "编辑命令组" : "新建命令组")
                .setView(box)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        saveGroupFromInput(editIndex, nameEt, cmdEt);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void saveGroupFromInput(int editIndex, EditText nameEt, EditText cmdEt) {
        String name = nameEt.getText().toString().trim();
        if (name.isEmpty()) {
            name = "未命名";
        }
        CommandGroup g = new CommandGroup(name);
        for (String line : cmdEt.getText().toString().split("\n")) {
            String l = line.trim();
            if (!l.isEmpty()) {
                g.cmds.add(l);
            }
        }
        if (g.execLines().isEmpty()) {
            toast("至少要有一条命令");
            return;
        }
        if (editIndex >= 0 && editIndex < groups.size()) {
            groups.set(editIndex, g);
        } else {
            groups.add(g);
        }
        saveGroups();
        batchAdapter.notifyDataSetChanged();
        updateBatchMsg();
    }

    private class BatchAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return groups.size();
        }

        @Override
        public Object getItem(int i) {
            return groups.get(i);
        }

        @Override
        public long getItemId(int i) {
            return i;
        }

        @Override
        public View getView(int i, View convert, ViewGroup parent) {
            View v = convert;
            if (v == null) {
                v = getLayoutInflater().inflate(R.layout.item_batch, parent, false);
            }
            CommandGroup g = groups.get(i);
            TextView name = v.findViewById(R.id.batchName);
            TextView info = v.findViewById(R.id.batchInfo);
            TextView count = v.findViewById(R.id.batchCount);
            name.setText(g.name);
            List<String> todo = g.execLines();
            count.setText(todo.size() + " 条");
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < todo.size() && k < 2; k++) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append("· ").append(todo.get(k));
            }
            if (todo.size() > 2) {
                sb.append("\n… 共 ").append(todo.size()).append(" 条");
            }
            info.setText(sb.toString());
            return v;
        }
    }

    // ==================== 终端：提交与分发 ====================

    private void submit() {
        if (running) {
            toast("批量执行中，先点停止");
            return;
        }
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
            setRunning(false);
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

    /**
     * 批量执行时锁住输入：发送按钮变「停止」，输入框禁用。
     * 当前正在跑的那条命令无法中途打断，停止是让它跑完、后面的不再执行。
     */
    private void setRunning(boolean run) {
        if (running == run) {
            return;
        }
        running = run;
        send.setText(run ? "停止" : "发送");
        send.setBackgroundResource(run ? R.drawable.bg_stop_btn : R.drawable.bg_send_btn);
        cmd.setEnabled(!run);
        cmd.setAlpha(run ? 0.5f : 1f);
    }

    private void stopBatch() {
        stopRequested = true;
        int left = queue.size();
        queue.clear();
        // 关掉当前连接，让阻塞中的 adb 命令/$wait 查询立刻返回
        AdbClient.cancel();
        appendLine("── 已停止" + (left > 0 ? "，取消 " + left + " 条待执行命令" : "") + " ──", C_ORANGE);
        setRunning(false);
    }

    private void dispatch(String raw, final Runnable done) {
        if (raw.startsWith("$")) {
            runBuiltin(raw.substring(1).trim(), done);
            return;
        }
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
            final String remote = parts[parts.length - 1];
            File local = new File(parts[0]);
            appendLine("$ " + raw);
            if (!local.isFile()) {
                appendLine("[错误] 本地文件不存在：" + local.getAbsolutePath(), C_RED);
                done.run();
                return;
            }
            pushFile(local, remote, done);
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

    // ==================== 内置命令（$ 开头） ====================

    private void runBuiltin(String raw, final Runnable done) {
        if (raw.startsWith("wget ")) {
            doWget(raw.substring(5).trim(), done);
            return;
        }
        if (raw.equals("wget")) {
            appendLine("用法：$wget <url> <保存路径>");
            done.run();
            return;
        }
        appendLine("[内置] 未知命令：$" + raw, C_RED);
        done.run();
    }

    /**
     * $wget <url> <保存路径>：下载到手机本地，不碰车机。
     * 推到车机用下一条 adb push，两步分开看得清。
     */
    private void doWget(final String args, final Runnable done) {
        String[] p = args.split("\\s+");
        if (p.length < 2) {
            appendLine("用法：$wget <url> <保存路径>");
            appendLine("  例：$wget https://x/y.apk /sdcard/Download/y.apk");
            done.run();
            return;
        }
        final String url = p[0];
        String path = p[1];
        File dest = new File(path);
        // 给的是目录（或以 / 结尾）就拼上 URL 里的文件名
        if (path.endsWith("/") || dest.isDirectory()) {
            dest = new File(dest, nameOf(url));
        }
        final File target = dest;
        appendLine("$ $wget " + url + " " + target.getAbsolutePath());

        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    File parent = target.getParentFile();
                    if (parent != null && !parent.exists()) {
                        parent.mkdirs();
                    }
                    downloadTo(url, target);
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            appendLine("[下载失败] " + t, C_RED);
                            done.run();
                        }
                    });
                    return;
                }
                final long size = target.length();
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        appendLine("[下载] " + target.getAbsolutePath() + "  " + human(size), C_GREEN_OK);
                        done.run();
                    }
                });
            }
        });
    }

    /** 本地文件推到车机；目标目录不存在先建。批量 adb push 走这条。 */
    private void pushFile(final File local, final String remote, final Runnable done) {
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    AdbClient.execSync(MainActivity.this, host, port,
                            "mkdir -p \"" + parentOf(remote) + "\"");
                } catch (Throwable ignore) {
                }
                AdbClient.push(MainActivity.this, host, port, local, remote,
                        new AdbClient.Progress() {
                            @Override
                            public void onProgress(long d, long total) {
                            }

                            @Override
                            public void onDone(final String error) {
                                ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (error != null) {
                                            if (stopRequested) {
                                                appendLine("[已停止]", C_ORANGE);
                                            } else {
                                                appendLine("[推送失败] " + error, C_RED);
                                                connState = -1;
                                            }
                                        } else {
                                            appendLine("[已推送] " + human(local.length())
                                                    + " -> " + remote, C_GREEN_OK);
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

    private static void downloadTo(String url, File dest) throws Exception {
        java.net.HttpURLConnection c =
                (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "mg4shell");
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) {
            c.disconnect();
            throw new Exception("HTTP " + code);
        }
        InputStream is = c.getInputStream();
        FileOutputStream os = new FileOutputStream(dest);
        copy(is, os);
        is.close();
        os.close();
        c.disconnect();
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
                                appendLine("[已终止：超过 30 秒]", C_RED);
                            }
                        });
                    }
                } catch (Throwable t) {
                    final String msg = t.getClass().getSimpleName() + ": " + t.getMessage();
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            appendLine("[错误] " + msg, C_RED);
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
                                    if (stopRequested) {
                                        appendLine("[已停止]", C_ORANGE);
                                    } else {
                                        connState = -1;
                                        appendLine("[错误] " + error, C_RED);
                                    }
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
        appendLine(line, 0);
    }

    /** color 为 0 时用默认色，否则整行上色。 */
    private void appendLine(String line, int color) {
        CharSequence cur = output.getText();
        if (cur.length() > 0 && cur.charAt(cur.length() - 1) != '\n') {
            output.append("\n");
        }
        if (color == 0) {
            output.append(line + "\n");
        } else {
            SpannableString sp = new SpannableString(line + "\n");
            sp.setSpan(new ForegroundColorSpan(color), 0, sp.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            output.append(sp);
        }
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
                        String dst = join(parentOf(fullPath), nn);
                        // 末尾校验目标文件已存在，否则报失败（mv 失败不一定非零退出）
                        remoteExec("mv '" + fullPath + "' '" + dst + "' && [ -e '" + dst + "' ] && echo " + OK_MARK,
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
                        // 末尾校验文件确实没了：rm -f 对不存在的文件也返回 0，不校验会报假成功
                        remoteExec("rm -rf '" + fullPath + "' && [ ! -e '" + fullPath + "' ] && echo " + OK_MARK,
                                "已删除 " + name);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 执行远程命令。command 末尾必须带 {@code && echo __OK__}：rm/mv 失败时退出码也可能是 0，
     * 只看有没有异常会把失败当成功，所以改成看输出里有没有标记。
     */
    private void remoteExec(final String command, final String okMsg) {
        fileMsg.setText("执行中…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                final StringBuilder out = new StringBuilder();
                AdbClient.exec(MainActivity.this, host, port, command, new AdbClient.Listener() {
                    @Override
                    public void onData(String text) {
                        out.append(text);
                    }

                    @Override
                    public void onDone(final String error) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                String text = out.toString().trim();
                                if (error != null) {
                                    fileMsg.setText("失败：" + error);
                                } else if (text.indexOf(OK_MARK) < 0) {
                                    // 没拿到标记：把 shell 的原始报错显示出来
                                    fileMsg.setText(text.isEmpty() ? "操作未生效" : "失败：" + text);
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

    /**
     * 上传完成后追问：如果是 APK，问要不要直接装。
     * 车机桌面只认 installer=com.zone.hmi.appstore 的包，手动敲 pm install 很容易漏 -i。
     */
    private void askInstallApk(final String name, final String remote) {
        if (name == null || !name.toLowerCase().endsWith(".apk")) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(name)
                .setMessage("已上传到 " + remote
                        + "\n\n以应用商店渠道安装？\n（带 -i com.zone.hmi.appstore，桌面图标才正常）")
                .setPositiveButton("安装", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        installApk(name, remote);
                    }
                })
                .setNegativeButton("仅上传", null)
                .show();
    }

    /** 商店渠道安装：pm install -r -i com.zone.hmi.appstore <车机路径> */
    private void installApk(final String name, final String remote) {
        fileMsg.setText("安装 " + name + " …");
        io.execute(new Runnable() {
            @Override
            public void run() {
                final String out;
                try {
                    out = AdbClient.execSync(MainActivity.this, host, port,
                            "pm install -r -i com.zone.hmi.appstore \"" + remote + "\"");
                } catch (Throwable t) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            fileMsg.setText("安装失败：" + t);
                        }
                    });
                    return;
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        String text = out == null ? "" : out.trim();
                        if (text.contains("Success")) {
                            fileMsg.setText("已安装 " + name);
                            loadDir(currentPath);
                        } else {
                            fileMsg.setText("安装失败：" + (text.isEmpty() ? "无输出" : text));
                        }
                    }
                });
            }
        });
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
                                    /* APK 追问一次：要不要直接装 */
                                    askInstallApk(name, remote);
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
