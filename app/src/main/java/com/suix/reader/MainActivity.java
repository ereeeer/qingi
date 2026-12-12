package com.suix.reader;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.StatusBarManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.EditText;
import android.text.InputType;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;

public final class MainActivity extends Activity implements TranslationEngine.Listener {
    private static final int PAPER = 0xfff7f6f0;
    private static final int WHITE = 0xfffffefa;
    private static final int INK = 0xff142c25;
    private static final int MUTED = 0xff54665e;
    private static final int LINE = 0xffe4e7dd;
    private static final int GREEN = 0xff174236;
    private static final int LIME = 0xffe7f58d;
    private static final int CREATE_DIAGNOSTICS = 42;


    private final TranslationEngine engine = TranslationEngine.INSTANCE;
    private SharedPreferences prefs;
    private TextView action, share;
    private final Runnable shareState = () -> share.setText(ScreenShareService.active ? "停止共享屏幕" : "共享屏幕 · 连续跟随");
    private TextView status;
    private TextView direction;
    private TextView heroSubtitle;
    private TextView sourceValue;
    private TextView targetValue;
    private TextView modelValue;
    private TextView modeValue;
    private TextView fontValue;
    private TextView compareValue;
    private TextView ballValue;
    private TextView azureValue;
    private TextView baiduValue;
    private LinearLayout azureGroup;
    private TextView translatedTab;
    private TextView originalTab;
    private TextView previewTitle;
    private TextView previewText;
    private boolean previewTranslated = true;
    private java.util.ArrayList<String> pendingReportNames;
    private boolean loadingReportList;
    private TextView exportValue;

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = SettingsStore.prefs(this);
        if (savedInstanceState != null) {
            previewTranslated = savedInstanceState.getBoolean("preview", true);
            pendingReportNames = savedInstanceState.getStringArrayList("pendingReports");
        }
        setContentView(createPage());
        engine.addListener(this);
        openPanel(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openPanel(intent);
    }

    private void openPanel(Intent intent) {
        String panel = intent.getStringExtra("panel");
        if (panel == null || panel.isEmpty()) return;
        intent.removeExtra("panel");
        getWindow().getDecorView().post(() -> {
            switch (panel) {
                case "language" -> chooseLanguage(false);
                case "font" -> chooseFontSize();
                default -> { }
            }
        });
    }

    @Override protected void onResume() {
        super.onResume();
        ScreenShareService.stateChanged = shareState;
        shareState.run();
        if (SettingsStore.active(this)) prepareActive(false);
        engine.checkOfflineModels(SettingsStore.source(this), SettingsStore.target(this));
        sync();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("preview", previewTranslated);
        if (pendingReportNames != null) out.putStringArrayList("pendingReports", pendingReportNames);
        super.onSaveInstanceState(out);
    }

    @Override protected void onDestroy() {
        engine.removeListener(this);
        if (ScreenShareService.stateChanged == shareState) ScreenShareService.stateChanged = null;
        super.onDestroy();
    }

    @Override public void engineChanged() {
        sync();
    }

    private View createPage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(PAPER);
        LinearLayout page = column();
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2));
        LinearLayout content = column();
        content.setPadding(dp(22), dp(14), dp(22), dp(32));
        int screen = getResources().getDisplayMetrics().widthPixels;
        page.addView(content, new LinearLayout.LayoutParams(Math.min(screen, dp(550)), -2));

        LinearLayout masthead = row();
        masthead.setGravity(Gravity.CENTER_VERTICAL);
        TextView brand = label("轻译", 24, INK, true);
        brand.setOnLongClickListener(view -> {
            String message = "Sentry test error " + java.time.Instant.now();
            io.sentry.Sentry.captureException(new Exception(message));
            Toast.makeText(this, "已发送测试错误", Toast.LENGTH_SHORT).show();
            return true;
        });
        Mark appMark = new Mark(false);
        appMark.setBackground(shape(GREEN, 13, Color.TRANSPARENT));
        masthead.addView(appMark, new LinearLayout.LayoutParams(dp(43), dp(43)));
        LinearLayout.LayoutParams brandParams = new LinearLayout.LayoutParams(-2, -2);
        brandParams.leftMargin = dp(12);
        masthead.addView(brand, brandParams);
        masthead.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        status = label("", 12, GREEN, true);
        status.setPadding(dp(12), dp(7), dp(12), dp(7));
        masthead.addView(status);
        content.addView(masthead, new LinearLayout.LayoutParams(-1, dp(48)));

        FrameLayout hero = new FrameLayout(this);
        hero.setBackground(shape(GREEN, 26, Color.TRANSPARENT));
        hero.setClipToOutline(true);
        FrameLayout.LayoutParams patternParams = new FrameLayout.LayoutParams(dp(142), dp(155), Gravity.TOP | Gravity.END);
        patternParams.setMarginEnd(dp(1));
        patternParams.topMargin = dp(3);
        hero.addView(new Mark(true), patternParams);
        LinearLayout heroBody = column();
        heroBody.setPadding(dp(20), dp(21), dp(20), dp(18));
        hero.addView(heroBody, new FrameLayout.LayoutParams(-1, -2));
        TextView title = label("伴随翻译", 29, WHITE, true);
        heroBody.addView(title);
        direction = label("", 15, LIME, true);
        insert(heroBody, direction, 6);
        heroSubtitle = label("", 13, 0xffd1e1d7, false);
        heroSubtitle.setLineSpacing(dp(3), 1);
        LinearLayout.LayoutParams subtitleParams = new LinearLayout.LayoutParams(-1, -2);
        subtitleParams.topMargin = dp(8);
        subtitleParams.rightMargin = dp(72);
        heroBody.addView(heroSubtitle, subtitleParams);
        action = label("", 15, INK, true);
        action.setGravity(Gravity.CENTER);
        action.setMinHeight(dp(49));
        action.setBackground(ripple(LIME, 15, Color.TRANSPARENT));
        action.setOnClickListener(view -> toggleReading());
        insert(heroBody, action, 23);
        share = label("共享屏幕 · 连续跟随", 15, WHITE, true);
        share.setGravity(Gravity.CENTER);
        share.setMinHeight(dp(44));
        share.setBackground(ripple(GREEN, 15, 0xff819b8f));
        share.setOnClickListener(view -> startOrStopScreenShare());
        insert(heroBody, share, 8);
        insert(heroBody, label("画面只在本机检测滚动，可随时停止。", 12, 0xffd1e1d7, false), 4);
        insert(content, hero, 18);

        insert(content, section("排版示例"), 23);
        LinearLayout preview = column();
        preview.setPadding(dp(14), dp(14), dp(14), dp(12));
        preview.setBackground(shape(WHITE, 22, LINE));

        LinearLayout browserBar = row();
        browserBar.setGravity(Gravity.CENTER_VERTICAL);
        Mark browserMark = new Mark(false);
        browserMark.setBackground(shape(0xffe8eee6, 8, Color.TRANSPARENT));
        browserBar.addView(browserMark, new LinearLayout.LayoutParams(dp(29), dp(29)));
        TextView browserTitle = label("旅行手记", 12, MUTED, true);
        LinearLayout.LayoutParams browserTitleParams = new LinearLayout.LayoutParams(0, -2, 1);
        browserTitleParams.leftMargin = dp(8);
        browserBar.addView(browserTitle, browserTitleParams);
        LinearLayout tabs = row();
        tabs.setPadding(dp(3), dp(3), dp(3), dp(3));
        tabs.setBackground(shape(0xffedf0e8, 10, Color.TRANSPARENT));
        originalTab = tab("原文", false);
        translatedTab = tab("译文", true);
        tabs.addView(originalTab);
        tabs.addView(translatedTab);
        browserBar.addView(tabs);
        preview.addView(browserBar, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout article = column();
        article.setPadding(dp(12), dp(12), dp(12), dp(12));
        article.setBackground(shape(0xfff3f4ec, 13, Color.TRANSPARENT));
        previewTitle = label("", 19, INK, true);
        previewText = label("", 13, MUTED, false);
        previewText.setLineSpacing(dp(4), 1);
        article.addView(previewTitle);
        insert(article, previewText, 5);
        insert(preview, article, 11);
        insert(content, preview, 9);
        syncPreview();

        insert(content, section("翻译设置"), 22);
        LinearLayout controls = column();
        controls.setBackground(shape(WHITE, 22, LINE));
        sourceValue = setting(controls, "原文语言", true, () -> {
            if (SettingsStore.online(this)) {
                new AlertDialog.Builder(this).setTitle("自动识别原文")
                        .setMessage("在线翻译自动识别语种。图片识字会使用这里选择的文字体系。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("选择图片识字语言", (dialog, button) -> chooseLanguage(true)).show();
            } else chooseLanguage(true);
        });
        targetValue = setting(controls, "译文语言", true, () -> chooseLanguage(false));
        modeValue = setting(controls, "翻译方式", true, this::chooseTranslationMode);
        fontValue = setting(controls, "译文字号", true, this::chooseFontSize);
        compareValue = setting(controls, "原文对照", true, () -> toggle(SettingsStore.COMPARE, false));
        ballValue = setting(controls, "悬浮球", true, () -> toggle(SettingsStore.BALL, true));
        azureGroup = column();
        azureValue = setting(azureGroup, "微软翻译", true, () -> chooseOnlineProvider(false));
        baiduValue = setting(azureGroup, "百度翻译（英译中）", true, () -> chooseOnlineProvider(true));
        controls.addView(azureGroup);
        LinearLayout modelGroup = column();
        modelValue = setting(modelGroup, "离线翻译模型", true, () -> {
            engine.prepareOfflineModels(SettingsStore.source(this), SettingsStore.target(this), true);
            sync();
        });
        controls.addView(modelGroup);

        LinearLayout ocrRow = row();
        ocrRow.setGravity(Gravity.CENTER_VERTICAL);
        ocrRow.setPadding(dp(15), dp(11), dp(15), dp(11));
        LinearLayout ocrBody = column();
        ocrBody.addView(label("图片与画面识字", 15, INK, true));
        TextView ocrNote = label(Build.VERSION.SDK_INT >= 34 ? "识别截图、漫画和自绘文字；难辨小字会在本机补扫" : "适用于 Android 14 及以上", 11, MUTED, false);
        insert(ocrBody, ocrNote, 3);
        ocrRow.addView(ocrBody, new LinearLayout.LayoutParams(0, -2, 1));
        Switch ocr = new Switch(this);
        ocr.setContentDescription("图片与画面识字");
        ocr.setChecked(SettingsStore.ocr(this));
        ocr.setEnabled(Build.VERSION.SDK_INT >= 34);
        ocr.setOnCheckedChangeListener((button, checked) -> prefs.edit().putBoolean(SettingsStore.OCR, checked).apply());
        ocrRow.addView(ocr, new LinearLayout.LayoutParams(-2, dp(38)));
        controls.addView(ocrRow);
        if (Build.VERSION.SDK_INT >= 33) {
            divider(controls);
            setting(controls, "快捷设置开关", false, this::addTile).setText("添加");
        }
        divider(controls);
        exportValue = setting(controls, "导出运行记录", false, this::chooseReportDestination);
        exportValue.setText("保存 TXT");
        insert(content, controls, 9);
        TextView privacy = label("离线模型下载后在设备上翻译。在线模式会提前发送邻近待译段落。离线语言不等于图片识字语言；图片识字始终在本机处理。", 12, MUTED, false);
        privacy.setLineSpacing(dp(4), 1);
        privacy.setPadding(dp(3), 0, dp(3), 0);
        insert(content, privacy, 14);
        return scroll;
    }

    private void chooseReportDestination() {
        if (loadingReportList) return;
        // A new tap on this foreground Activity can retry a picker lost to process recreation.
        pendingReportNames = null;
        loadingReportList = true;
        exportValue.setText("正在读取…");
        ReadingReports.IO.execute(() -> {
            try {
                java.io.File[] files = ReadingReports.forExport(getApplicationContext());
                if (files.length == 0) {
                    long connected = getSharedPreferences("report-state", MODE_PRIVATE).getLong("connected", 0);
                    String state = connected == 0 ? "尚未记录到服务连接" : "最近服务连接 " + java.text.DateFormat.getDateTimeInstance().format(new java.util.Date(connected));
                    runOnUiThread(() -> {
                        reportListLoaded();
                        if (!isDestroyed() && !isFinishing()) new AlertDialog.Builder(this).setTitle("未采集到阅读记录")
                                .setMessage(state + "。请开启伴随翻译，到第三方应用阅读后再导出。")
                                .setPositiveButton("知道了", null).show();
                    });
                    return;
                }
                String[] labels = new String[files.length];
                for (int i = 0; i < files.length; i++) {
                    java.util.regex.Pattern counts = java.util.regex.Pattern.compile("(?:^| )(draws|submittedSegments)=(\\d+)");
                    String draws = "0", segments = "0", version = "";
                    try (java.io.BufferedReader reader = java.nio.file.Files.newBufferedReader(files[i].toPath())) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (line.startsWith("versionName=")) version = line.substring(12) + " · ";
                            if (version.isEmpty() && line.startsWith("SUIYI_RUNTIME_DIAGNOSTICS")) {
                                java.util.regex.Matcher code = java.util.regex.Pattern.compile("versionCode=(\\d+)").matcher(line);
                                if (code.find()) version = "版本号 " + code.group(1) + " · ";
                            }
                            java.util.regex.Matcher m = counts.matcher(line);
                            if (m.find()) {
                                if ("draws".equals(m.group(1))) draws = m.group(2);
                                else { segments = m.group(2); break; }
                            }
                        }
                    }
                    labels[i] = java.text.DateFormat.getDateTimeInstance().format(new java.util.Date(files[i].lastModified()))
                            + "\n" + version + "提交 " + segments + " 段 · 绘制 " + draws + " 次";
                }
                runOnUiThread(() -> {
                    reportListLoaded();
                    if (isDestroyed() || isFinishing() || pendingReportNames != null) return;
                    showReportSelection(files, labels);
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    reportListLoaded();
                    if (!isDestroyed() && !isFinishing()) Toast.makeText(this, "读取本机记录失败", Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void reportListLoaded() {
        loadingReportList = false;
        exportValue.setText("保存 TXT");
    }

    private void showReportSelection(java.io.File[] files, String[] labels) {
        boolean[] checked = new boolean[files.length];
        checked[0] = true;
        boolean downloads = Build.VERSION.SDK_INT >= 29;
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle("选择要导出的记录")
                .setMultiChoiceItems(labels, checked, (window, index, selected) -> {
                    checked[index] = selected;
                    updateReportSelection((AlertDialog) window, checked);
                })
                .setNegativeButton(downloads ? "另存为…" : "取消", (window, button) -> {
                    if (downloads) openReportPicker(selectedReports(files, checked));
                })
                .setPositiveButton(downloads ? "保存到下载" : "导出", null);
        if (checked.length > 1) builder.setNeutralButton("全选", null);
        else if (downloads) builder.setNeutralButton("取消", null);
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(window -> {
            if (checked.length > 1) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                boolean select = selectedCount(checked) != checked.length;
                for (int i = 0; i < checked.length; i++) {
                    checked[i] = select;
                    dialog.getListView().setItemChecked(i, select);
                }
                updateReportSelection(dialog, checked);
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                java.util.List<String> names = selectedReports(files, checked);
                if (downloads) saveToDownloads(dialog, checked, names);
                else {
                    dialog.dismiss();
                    openReportPicker(names);
                }
            });
            updateReportSelection(dialog, checked);
        });
        dialog.show();
    }

    private static java.util.List<String> selectedReports(java.io.File[] files, boolean[] checked) {
        java.util.ArrayList<String> names = new java.util.ArrayList<>();
        for (int i = 0; i < checked.length; i++) if (checked[i]) names.add(files[i].getName());
        return names;
    }

    @android.annotation.TargetApi(29)
    private void saveToDownloads(AlertDialog dialog, boolean[] checked, java.util.List<String> names) {
        if (names.isEmpty()) return;
        String filename = ReportArchive.exportName(names.size(), System.currentTimeMillis());
        android.content.Context app = getApplicationContext();
        dialog.setTitle("正在保存…");
        dialog.getListView().setEnabled(false);
        for (int button : new int[]{AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_POSITIVE})
            dialog.getButton(button).setEnabled(false);
        ReadingReports.IO.execute(() -> {
            try {
                ReportArchive.Selection selection = ReportArchive.select(ReadingReports.dir(app), names);
                ReportDownloads.save(app.getContentResolver(), selection, filename);
                runOnUiThread(() -> {
                    if (!isDestroyed() && dialog.isShowing()) dialog.dismiss();
                    Toast.makeText(app, "已保存到 下载/Qingi/" + filename, Toast.LENGTH_LONG).show();
                });
            } catch (IOException | RuntimeException failure) {
                runOnUiThread(() -> {
                    if (isDestroyed() || !dialog.isShowing()) {
                        Toast.makeText(app, "保存失败，记录仍在轻译中", Toast.LENGTH_LONG).show();
                        return;
                    }
                    dialog.getListView().setEnabled(true);
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(true);
                    updateReportSelection(dialog, checked);
                    dialog.setTitle("保存失败，可重试或点「另存为」");
                });
            }
        });
    }

    private static int selectedCount(boolean[] checked) {
        int count = 0;
        for (boolean selected : checked) if (selected) count++;
        return count;
    }

    private static void updateReportSelection(AlertDialog dialog, boolean[] checked) {
        int count = selectedCount(checked);
        android.widget.Button export = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        export.setEnabled(count > 0);
        dialog.setTitle("导出运行记录（已选 " + count + " 份）");
        if (Build.VERSION.SDK_INT >= 29) dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(count > 0);
        if (checked.length > 1) dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                .setText(count == checked.length ? "取消全选" : "全选");
    }

    private void openReportPicker(java.util.List<String> names) {
        if (names.isEmpty() || pendingReportNames != null) return;
        pendingReportNames = new java.util.ArrayList<>(names);
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, ReportArchive.exportName(names.size(), System.currentTimeMillis()));
        try {
            startActivityForResult(intent, CREATE_DIAGNOSTICS);
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            pendingReportNames = null;
            Toast.makeText(this, "系统文件选择器不可用", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 43) {
            if (result == RESULT_OK && data != null && SettingsStore.active(this) && SettingsStore.granted(this)) {
                try { startForegroundService(new Intent(this, ScreenShareService.class).putExtra("grant", data)); }
                catch (RuntimeException unavailable) { Toast.makeText(this,"无法启动屏幕共享",Toast.LENGTH_SHORT).show(); }
            }
            return;
        }
        if (request != CREATE_DIAGNOSTICS) return;
        java.util.ArrayList<String> requested = pendingReportNames;
        pendingReportNames = null;
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        if (requested == null || requested.isEmpty()) {
            Toast.makeText(this, "请重新选择要导出的记录", Toast.LENGTH_SHORT).show();
            return;
        }
        Uri destination = data.getData();
        android.content.Context app = getApplicationContext();
        ReadingReports.IO.execute(() -> {
            String status;
            try {
                ReportArchive.Selection selection = ReportArchive.select(ReadingReports.dir(app), requested);
                try (OutputStream output = app.getContentResolver().openOutputStream(destination, "w")) {
                    if (output == null) throw new IOException("Document could not be opened");
                    selection.exportTo(output);
                }
                status = requested.size() == 1 ? "运行记录已保存" : "已合并保存 " + requested.size() + " 份记录";
            } catch (IOException | RuntimeException failure) {
                status = "另存失败，记录仍在轻译中，可换位置重试";
            }
            String message = status;
            runOnUiThread(() -> Toast.makeText(app, message, Toast.LENGTH_SHORT).show());
        });
    }

    private void sync() {
        if (action == null) return;
        boolean active = SettingsStore.active(this);
        boolean granted = SettingsStore.granted(this);
        String source = SettingsStore.source(this);
        String target = SettingsStore.target(this);
        boolean online = SettingsStore.online(this);
        TranslationEngine.State current = engine.stateFor(source, target, online);
        TranslationEngine.State model = engine.stateFor(source, target, false);
        boolean limited = online && engine.onlineThrottled();
        direction.setText((online ? "自动识别" : SettingsStore.name(source)) + " → " + SettingsStore.name(target)
                + (online ? " · 在线" : " · 离线"));
        status.setText(!granted ? "○ 未授权" : !active ? "○ 已暂停" : switch (current) {
            case READY -> limited && model != TranslationEngine.State.READY ? "○ 在线限流" : "● 运行中";
            case ERROR -> limited ? "○ 在线限流" : online ? "○ 网络异常" : "○ 模型不可用";
            default -> "○ 准备中";
        });
        status.setBackground(shape(active && current == TranslationEngine.State.READY
                && (!limited || model == TranslationEngine.State.READY) ? 0xffe5efc5 : 0xffeaece4, 18, Color.TRANSPARENT));
        action.setText(active ? "暂停伴随翻译" : "开启伴随翻译");
        heroSubtitle.setText(active ? switch (current) {
            case READY -> limited && model != TranslationEngine.State.READY
                    ? "在线服务已限流。准备离线模型后，可用于回退。" : "切换到其他应用，译文会随页面更新。";
            case ERROR -> limited ? "在线服务已限流。可在翻译设置中准备离线模型。"
                    : online ? "在线服务暂不可用，稍后自动重试。"
                    : modelErrorLabel(engine.modelError(source, target)) + "。可在翻译设置中重试。";
            default -> online ? "切换到其他应用即可开始在线翻译。"
                    : "正在准备设备端翻译模型，请保持网络连接。";
        } : online ? "开启并授权后即可在线翻译，无需填写密钥。"
                : granted ? "开启后，切换到常用应用即可在原位阅读译文。"
                : "开启伴随翻译并授权一次，即可在正在使用的应用上翻译。");
        action.setContentDescription(action.getText() + (granted ? "" : "，需要开启无障碍服务"));
        sourceValue.setText(online ? "自动识别  ›" : SettingsStore.name(source) + "  ›");
        targetValue.setText(SettingsStore.name(target) + "  ›");
        modeValue.setText(online ? "在线  ›" : "离线  ›");
        fontValue.setText(getString(R.string.font_scale_value, SettingsStore.fontScale(this)));
        azureGroup.setVisibility(online ? View.VISIBLE : View.GONE);
        azureValue.setText(prefs.contains(SettingsStore.AZURE_KEY)
                && !prefs.getString(SettingsStore.AZURE_KEY, "").isEmpty() ? "已配置  ›" : "可选配置  ›");
        baiduValue.setText(!prefs.getString(SettingsStore.BAIDU_APP_ID, "").isEmpty()
                && !prefs.getString(SettingsStore.BAIDU_KEY, "").isEmpty() ? "已配置  ›" : "可选配置  ›");
        compareValue.setText(SettingsStore.compare(this) ? "开启" : "关闭");
        ballValue.setText(SettingsStore.ball(this) ? "显示" : "隐藏");
        modelValue.setText(switch (model) {
            case IDLE -> "准备模型  ›";
            case DOWNLOADING -> "正在准备";
            case READY -> "已就绪";
            case ERROR -> modelErrorLabel(engine.modelError(source, target)) + "  ›";
        });
        modelValue.setContentDescription(modelValue.getText());
    }

    private static String modelErrorLabel(int code) {
        return switch (code) {
            case com.google.mlkit.common.MlKitException.NETWORK_ISSUE -> "模型网络不可用";
            case com.google.mlkit.common.MlKitException.NOT_ENOUGH_SPACE -> "存储空间不足";
            case com.google.mlkit.common.MlKitException.DEADLINE_EXCEEDED -> "模型下载超时";
            case com.google.mlkit.common.MlKitException.INVALID_ARGUMENT -> "请选择不同的语种";
            default -> "模型下载失败" + (code == 0 ? "" : "（" + code + "）");
        };
    }

    private void startOrStopScreenShare() {
        if (ScreenShareService.active) {
            stopService(new Intent(this, ScreenShareService.class));
            return;
        }
        if (!SettingsStore.granted(this)) {
            toggleReading();
            Toast.makeText(this, "开启无障碍后，请返回再点屏幕共享", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!SettingsStore.active(this)) {
            toggleReading();
            if (!SettingsStore.active(this)) return;
        }
        try {
            startActivityForResult(getSystemService(android.media.projection.MediaProjectionManager.class)
                    .createScreenCaptureIntent(), 43);
        } catch (RuntimeException unavailable) {
            Toast.makeText(this, "系统无法启动屏幕共享", Toast.LENGTH_SHORT).show();
        }
    }

    private void toggleReading() {
        boolean granted = SettingsStore.granted(this);
        boolean firstOnline = SettingsStore.firstActivation(this) && SettingsStore.online(this);
        if (!granted || firstOnline) {
            String explanation = granted ? "开启后即可在其他应用中阅读译文。"
                    : "伴随翻译需要读取其他应用中可见文字的位置。请在系统设置中打开「轻译」。";
            if (SettingsStore.online(this)) {
                explanation += " 在线模式会把待译文字发给翻译服务，默认使用无需密钥的 MyMemory，画面识字在本机完成。";
            } else {
                explanation += " 图片识字在本机完成。";
            }
            new AlertDialog.Builder(this)
                    .setTitle(granted ? "开启伴随翻译" : "开启无障碍服务")
                    .setMessage(explanation)
                    .setNegativeButton("取消", null)
                    .setPositiveButton(granted ? "开启" : "打开系统设置", (dialog, which) -> {
                        SettingsStore.setActive(this, true);
                        prepareActive(granted);
                        if (!granted) startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    }).show();
            return;
        }
        boolean activate = !SettingsStore.active(this);
        SettingsStore.setActive(this, activate);
        if (activate) prepareActive(true);
        sync();
    }

    private void prepareActive(boolean force) {
        engine.prepare(SettingsStore.source(this), SettingsStore.target(this), SettingsStore.online(this), force);
        sync();
    }

    private void chooseTranslationMode() {
        boolean online = SettingsStore.online(this);
        new AlertDialog.Builder(this)
                .setTitle("翻译方式")
                .setSingleChoiceItems(new String[]{"离线 · 设备端模型", "在线 · 自动识别"}, online ? 1 : 0,
                        (dialog, index) -> {
                            dialog.dismiss();
                            if (index == 1 && !online) {
                                new AlertDialog.Builder(this)
                                        .setTitle("启用在线翻译")
                                        .setMessage("在线翻译会把待译文字发给翻译服务。已配置的微软翻译优先使用，其次是已配置的百度英译中、设备端模型和可用的在线备用服务。截图和图片在本机识字。")
                                        .setNegativeButton("取消", null)
                                        .setPositiveButton("启用在线", (prompt, button) -> changeMode(true))
                                        .show();
                            } else if (index == 0 && online) {
                                changeMode(false);
                            }
                        })
                .setNegativeButton("取消", null).show();
    }

    private void changeMode(boolean online) {
        prefs.edit().putBoolean(SettingsStore.ONLINE, online).apply();
        if (SettingsStore.active(this)) prepareActive(true);
        sync();
    }

    private void toggle(String key, boolean initial) {
        prefs.edit().putBoolean(key, !prefs.getBoolean(key, initial)).apply();
        sync();
    }

    private void chooseOnlineProvider(boolean baidu) {
        String provider = baidu ? "百度翻译" : "微软翻译";
        String keyPref = baidu ? SettingsStore.BAIDU_KEY : SettingsStore.AZURE_KEY;
        String idPref = baidu ? SettingsStore.BAIDU_APP_ID : SettingsStore.AZURE_REGION;
        LinearLayout panel = column();
        panel.setPadding(dp(22), dp(14), dp(22), 0);
        panel.addView(label(baidu
                ? "填写百度翻译开放平台的 APP ID 和密钥。启用后，待译英文会发给百度。免费额度和超额计费以百度账号为准。"
                : "填写 Microsoft Azure Translator 密钥和资源区域。配置后优先用微软批量翻译。", 13, MUTED, false));
        EditText key = new EditText(this);
        key.setHint(baidu ? "百度应用密钥" : "Azure Translator 密钥");
        key.setSaveEnabled(false);
        key.setSingleLine();
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setText(TranslationCredentials.key(this, keyPref));
        panel.addView(key);
        EditText id = new EditText(this);
        id.setHint(baidu ? "百度 APP ID" : "资源区域，如 eastus");
        id.setSingleLine();
        id.setInputType(baidu ? InputType.TYPE_CLASS_NUMBER
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        id.setText(prefs.getString(idPref, ""));
        panel.addView(id);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(provider + "配置").setView(panel)
                .setNegativeButton("取消", null)
                .setNeutralButton("清除配置", (prompt, button) -> {
                    TranslationCredentials.store(this, keyPref, "", idPref, "");
                    sync();
                })
                .setPositiveButton("保存", null).create();
        dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String value = id.getText().toString().trim();
            String secret = key.getText().toString().trim();
            if (baidu && !value.matches("[0-9]+")) {
                id.setError("请输入百度 APP ID");
                return;
            }
            if (baidu && secret.isEmpty()) {
                key.setError("请输入百度应用密钥");
                return;
            }
            if (!TranslationCredentials.store(this, keyPref, secret, idPref,
                    baidu ? value : value.toLowerCase(java.util.Locale.ROOT))) {
                Toast.makeText(this, "设备无法保护并保存密钥", Toast.LENGTH_LONG).show();
                return;
            }
            sync();
            dialog.dismiss();
        });
    }

    private void chooseFontSize() {
        LinearLayout panel = column();
        panel.setPadding(dp(22), dp(14), dp(22), dp(5));
        TextView percent = label("", 14, GREEN, true);
        panel.addView(percent);
        SeekBar slider = new SeekBar(this);
        slider.setContentDescription("译文字号比例");
        slider.setMax(SettingsStore.MAX_FONT_SCALE - SettingsStore.MIN_FONT_SCALE);
        panel.addView(slider, new LinearLayout.LayoutParams(-1, dp(48)));
        TextView sample = label("沿着河岸慢慢走。译文按所选字号换行。", 16, INK, false);
        panel.addView(sample);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int scale = SettingsStore.MIN_FONT_SCALE + progress;
                percent.setText(getString(R.string.font_scale_percent, scale));
                sample.setTextSize(SettingsStore.bodyTextSp(scale));
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        int current = SettingsStore.fontScale(this);
        percent.setText(getString(R.string.font_scale_percent, current));
        sample.setTextSize(SettingsStore.bodyTextSp(current));
        slider.setProgress(current - SettingsStore.MIN_FONT_SCALE);
        new AlertDialog.Builder(this)
                .setTitle("译文字号")
                .setView(panel)
                .setNeutralButton("恢复默认", (dialog, button) -> setFontSize(SettingsStore.DEFAULT_FONT_SCALE))
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (dialog, button) ->
                        setFontSize(SettingsStore.MIN_FONT_SCALE + slider.getProgress()))
                .show();
    }

    private void setFontSize(int value) {
        prefs.edit().putInt(SettingsStore.FONT_SCALE, value).apply();
        syncPreview();
        sync();
    }

    private void chooseLanguage(boolean source) {
        String current = source ? SettingsStore.source(this) : SettingsStore.target(this);
        String other = source ? SettingsStore.target(this) : SettingsStore.source(this);
        int checked = -1;
        String[] names = new String[SettingsStore.CODES.length];
        for (int index = 0; index < SettingsStore.CODES.length; index++) {
            String code = SettingsStore.CODES[index];
            if (code.equals(current)) checked = index;
            names[index] = SettingsStore.name(code);
        }
        new AlertDialog.Builder(this)
                .setTitle(source ? "原文语言" : "译文语言")
                .setSingleChoiceItems(names, checked, (dialog, index) -> {
                    String value = SettingsStore.CODES[index];
                    SharedPreferences.Editor edit = prefs.edit();
                    edit.putString(source ? SettingsStore.SOURCE : SettingsStore.TARGET, value);
                    if (value.equals(other)) {
                        edit.putString(source ? SettingsStore.TARGET : SettingsStore.SOURCE, current);
                    }
                    edit.apply();
                    dialog.dismiss();
                    if (SettingsStore.active(this)) prepareActive(true);
                    engine.checkOfflineModels(SettingsStore.source(this), SettingsStore.target(this));
                    sync();
                })
                .setNegativeButton("取消", null).show();
    }

    private void addTile() {
        if (Build.VERSION.SDK_INT < 33) return;
        getSystemService(StatusBarManager.class).requestAddTileService(
                new ComponentName(this, ReadingTile.class), "轻译",
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_tile),
                getMainExecutor(), result -> {
                    if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED
                            || result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                        Toast.makeText(this, "可从系统快捷设置暂停或开启轻译", Toast.LENGTH_SHORT).show();
                    }
                });
    }

    private void syncPreview() {
        styleTab(translatedTab, previewTranslated);
        styleTab(originalTab, !previewTranslated);
        float scale = previewTranslated ? SettingsStore.fontScale(this) / 100f : 1f;
        previewTitle.setTextSize(19 * scale);
        previewText.setTextSize(previewTranslated ? SettingsStore.bodyTextSp(SettingsStore.fontScale(this)) : 13f);
        previewTitle.setText(previewTranslated ? "京都的一个清晨" : "A morning in Kyoto");
        previewText.setText(previewTranslated
                ? "沿着河岸慢慢走。天刚亮，街角的咖啡店已经亮起了灯。"
                : "Take the long way along the river. At first light, the café on the corner was already open.");
    }

    private TextView tab(String text, boolean translated) {
        TextView tab = label(text, 12, GREEN, true);
        tab.setGravity(Gravity.CENTER);
        tab.setPadding(dp(11), 0, dp(11), 0);
        tab.setLayoutParams(new LinearLayout.LayoutParams(-2, dp(35)));
        tab.setOnClickListener(view -> {
            previewTranslated = translated;
            syncPreview();
        });
        return tab;
    }

    private void styleTab(TextView tab, boolean selected) {
        tab.setSelected(selected);
        tab.setTextColor(selected ? INK : MUTED);
        tab.setBackground(ripple(selected ? WHITE : 0xffedf0e8, 8, Color.TRANSPARENT));
    }

    private TextView setting(LinearLayout box, String title, boolean line, Runnable open) {
        LinearLayout field = row();
        field.setGravity(Gravity.CENTER_VERTICAL);
        field.setPadding(dp(15), 0, dp(14), 0);
        field.addView(label(title, 15, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        TextView value = label("", 12, MUTED, true);
        field.addView(value);
        field.setBackground(ripple(Color.TRANSPARENT, 15, Color.TRANSPARENT));
        field.setOnClickListener(view -> open.run());
        box.addView(field, new LinearLayout.LayoutParams(-1, dp(51)));
        if (line) divider(box);
        return value;
    }

    private void divider(LinearLayout box) {
        View line = new View(this);
        line.setBackgroundColor(LINE);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(1));
        params.leftMargin = dp(15);
        params.rightMargin = dp(15);
        box.addView(line, params);
    }

    private TextView section(String text) {
        TextView heading = label(text, 17, INK, true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        return heading;
    }

    private TextView label(String text, float size, int color, boolean weight) {
        TextView textView = new TextView(this);
        textView.setText(text);
        textView.setTextColor(color);
        textView.setTextSize(size);
        textView.setFontFeatureSettings("kern");
        textView.setIncludeFontPadding(false);
        if (weight) textView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return textView;
    }

    private GradientDrawable shape(int fill, int radius, int stroke) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        if (stroke != Color.TRANSPARENT) background.setStroke(dp(1), stroke);
        return background;
    }

    private RippleDrawable ripple(int fill, int radius, int stroke) {
        return new RippleDrawable(ColorStateList.valueOf(0x24224637), shape(fill, radius, stroke),
                shape(Color.WHITE, radius, Color.TRANSPARENT));
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        return new LinearLayout(this);
    }

    private void insert(LinearLayout container, View child, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        container.addView(child, params);
    }

    private int dp(float value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private final class Mark extends View {
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean large;

        Mark(boolean large) {
            super(MainActivity.this);
            this.large = large;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int save = canvas.save();
            canvas.translate(getWidth() / 2f, getHeight() / 2f);
            float unit = Math.min(getWidth(), getHeight()) / (large ? 140f : 41f);
            canvas.scale(unit, unit);
            pen.setStrokeCap(Paint.Cap.ROUND);
            if (large) {
                pen.setStyle(Paint.Style.STROKE);
                pen.setStrokeWidth(1f);
                pen.setColor(0xff426a59);
                for (int radius = 22; radius <= 68; radius += 15) canvas.drawCircle(12, -4, radius, pen);
                canvas.drawLine(-48, -4, 73, -4, pen);
                canvas.drawLine(12, -65, 12, 58, pen);
                canvas.translate(12, -4);
                brackets(canvas, LIME, 17, 2, 7);
                pen.setStyle(Paint.Style.FILL);
                pen.setColor(LIME);
                canvas.drawCircle(-37, 0, 2.5f, pen);
                canvas.drawCircle(0, 52, 2f, pen);
                canvas.drawCircle(36, -36, 2.5f, pen);
            } else {
                brackets(canvas, getWidth() < dp(35) ? GREEN : LIME, 9f, 1.75f, 4.2f);
            }
            canvas.restoreToCount(save);
        }

        private void brackets(Canvas canvas, int color, float r, float s, float arm) {
            pen.setColor(color);
            pen.setStrokeWidth(s);
            pen.setStyle(Paint.Style.STROKE);
            for (int x : new int[]{-1, 1}) {
                for (int y : new int[]{-1, 1}) {
                    canvas.drawLine(x * r, y * r, x * (r - arm), y * r, pen);
                    canvas.drawLine(x * r, y * r, x * r, y * (r - arm), pen);
                }
            }
            canvas.drawLine(-r / 2f, 0, r / 2f, 0, pen);
        }
    }
}
