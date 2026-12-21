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
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.OutputStream;

public final class MainActivity extends Activity implements TranslationEngine.Listener {
    private static final int PAPER = 0xff0d171b;
    private static final int WHITE = 0xff17262c;
    private static final int INK = 0xfff1f6f4;
    private static final int MUTED = 0xffa7bbc0;
    private static final int LINE = 0xff293b42;
    private static final int GREEN = 0xff92e6c6;
    private static final int LIME = 0xff163638;
    private static final int CREATE_DIAGNOSTICS = 42;


    private final TranslationEngine engine = TranslationEngine.INSTANCE;
    private SharedPreferences prefs;
    private TextView action, share;
    private final Runnable shareState = () -> share.setText(ScreenShareService.active ? "共享中 · 停止" : "未共享  ›");
    private TextView status;
    private TextView direction;
    private TextView heroSubtitle;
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
        packs().listen(packListener);
        if (savedInstanceState != null) {
            if (savedInstanceState.getBoolean("settingsPage")) openSettings();
            int tab=savedInstanceState.getInt("languageTab",-1);
            if (tab>=0) {
                openLanguages(tab);
                viewingBergamot=savedInstanceState.getBoolean("directions",viewingBergamot);
                search.setText(savedInstanceState.getString("languageQuery",""));
            }
        }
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
        out.putBoolean("settingsPage",currentPage==settingsPage
                || currentPage==languagePage && returnPage==settingsPage);
        if (currentPage==languagePage) {
            out.putInt("languageTab",languageTab);
            out.putBoolean("directions",viewingBergamot);
            out.putString("languageQuery",search.getText().toString());
        }
        if (pendingReportNames != null) out.putStringArrayList("pendingReports", pendingReportNames);
        super.onSaveInstanceState(out);
    }

    @Override protected void onDestroy() {
        packs().unlisten(packListener);
        engine.removeListener(this);
        if (ScreenShareService.stateChanged == shareState) ScreenShareService.stateChanged = null;
        super.onDestroy();
    }

    @Override public void engineChanged() {
        sync();
    }

    private View home, settingsPage, returnPage, currentPage;
    private LinearLayout root;
    private final TextView[] modes=new TextView[4], ocrModes=new TextView[4];
    private TextView ocrNote, permission, packEntry, languageEntry;
    private boolean online(){return SettingsStore.online(this);}
    private void show(View page){
        root.removeAllViews();
        root.addView(page,new LinearLayout.LayoutParams(-1,-1));
        currentPage=page;
    }
    private void openSettings(){show(settingsPage);}
    @Override public void onBackPressed(){
        if(currentPage==languagePage) closeLanguages();
        else if(currentPage==settingsPage) show(home);
        else super.onBackPressed();
    }
    private LinearLayout card(){
        LinearLayout c=column();
        c.setBackground(shape(WHITE,19,LINE));
        return c;
    }
    private TextView button(String title,Runnable click){
        TextView b=label(title,14,GREEN,true);
        b.setMinHeight(dp(48));
        b.setMinWidth(dp(48));
        b.setPadding(dp(15),dp(6),dp(15),dp(6));
        b.setGravity(Gravity.CENTER);
        b.setBackground(ripple(WHITE,18,LINE));
        b.setOnClickListener(v->click.run());
        return b;
    }
    private LinearLayout header(String title,Runnable back){
        LinearLayout h=row();
        h.setGravity(Gravity.CENTER_VERTICAL);
        TextView arrow=button("‹",back);
        arrow.setTextSize(26);
        arrow.setContentDescription("返回");
        h.addView(arrow);
        TextView name=label(title,21,INK,true);
        name.setPadding(dp(14),0,0,0);
        h.addView(name,new LinearLayout.LayoutParams(0,-2,1));
        return h;
    }
    private TextView note(LinearLayout parent){
        TextView n=label("",13,MUTED,false);
        n.setLineSpacing(dp(3),1);
        n.setPadding(dp(15),dp(5),dp(15),dp(14));
        insert(parent,n,0);
        return n;
    }
    private LinearLayout segments(TextView[] buttons,String[] titles,java.util.function.IntConsumer change){
        LinearLayout grid=column();
        LinearLayout strip=row();
        strip.setPadding(dp(6),dp(6),dp(6),dp(6));
        for(int i=0;i<titles.length;i++){
            if(i==2 && titles.length==4){
                grid.addView(strip);
                strip=row();
                strip.setPadding(dp(6),0,dp(6),dp(6));
            }
            int index=i;
            TextView b=buttons[i]=button(titles[i],()->change.accept(index));
            b.setPadding(dp(2),dp(5),dp(2),dp(5));
            b.setTextSize(13);
            strip.addView(b,new LinearLayout.LayoutParams(0,-1,1));
        }
        grid.addView(strip);
        return grid;
    }
    private void highlight(TextView[] buttons,int selected){
        for(int i=0;i<buttons.length;i++){
            boolean on=i==selected;
            buttons[i].setSelected(on);
            buttons[i].setBackground(ripple(on?0xff244b46:0,14,on?0xff457d70:0));
            buttons[i].setTextColor(on?GREEN:MUTED);
        }
    }
    private int mode(){return online()?(prefs.getBoolean(SettingsStore.MEMORY_FIRST,false)?1:0):prefs.getBoolean(SettingsStore.BERGAMOT,false)?3:2;}
    private void selectMode(int index){
        if(mode()==index) {
            if(index==3 && !packs().complete(SettingsStore.source(this),SettingsStore.target(this))){openLanguages(2);return;}
            if(index==3 && engine.bergamotState()==TranslationEngine.State.ERROR && SettingsStore.active(this))prepareActive(true);
            return;
        }
        if(index==3 && BergamotPacks.route(SettingsStore.source(this),SettingsStore.target(this)).isEmpty()){
            toast("请先选择 Bergamot 支持的语言");
            openLanguages(0);return;
        }
        Runnable save=()->{
            prefs.edit().putBoolean(SettingsStore.ONLINE,index<2)
                    .putBoolean(SettingsStore.BERGAMOT,index==3)
                    .putBoolean(SettingsStore.MEMORY_FIRST,index==1).apply();
            if(index==3 && !packs().complete(SettingsStore.source(this),SettingsStore.target(this)))openLanguages(2);
            if(SettingsStore.active(this)) prepareActive(true);
            sync();
        };
        if(!online() && index<2 && prefs.getBoolean(SettingsStore.ACTIVE,false)){
            new AlertDialog.Builder(this).setTitle("切换到在线翻译")
                .setMessage("待译文字将发给翻译服务，截图留在本机。")
                .setPositiveButton("切换",(d,i)->save.run()).setNegativeButton("取消",null).show();
        } else save.run();
    }
    private void chooseOcr(int index){
        if(index!=0 && Build.VERSION.SDK_INT<34){
            toast("图片识别需要 Android 14 或更高版本");return;
        }
        prefs.edit().putBoolean(SettingsStore.OCR,index!=0)
                .putBoolean(SettingsStore.PADDLE,index==3).putBoolean(SettingsStore.ENGLISH_OCR,index==2).apply();
        sync();
    }
    private void toast(String text){Toast.makeText(this,text,Toast.LENGTH_SHORT).show();}
    private View createPage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(PAPER);
        LinearLayout page = column();
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2));
        LinearLayout content = column();
        content.setPadding(dp(18), dp(14), dp(18), dp(32));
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
        Mark appMark = new Mark();
        appMark.setBackground(shape(GREEN, 13, Color.TRANSPARENT));
        masthead.addView(appMark, new LinearLayout.LayoutParams(dp(43), dp(43)));
        LinearLayout.LayoutParams brandParams = new LinearLayout.LayoutParams(-2, -2);
        brandParams.leftMargin = dp(12);
        masthead.addView(brand, brandParams);
        masthead.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        TextView gear = button("设置", this::openSettings);
        masthead.addView(gear);
        insert(content,masthead,0);

        FrameLayout hero = new FrameLayout(this);
        hero.setBackground(shape(WHITE,24,0));
        hero.setClipToOutline(true);
        hero.addView(new Horizon(this),new FrameLayout.LayoutParams(-1,-1));
        LinearLayout body=column();
        body.setPadding(dp(20),dp(18),dp(20),dp(19));
        status=label("",12,GREEN,true);
        body.addView(status);
        direction=label("",21,INK,true);
        direction.setMaxWidth(dp(191));
        body.addView(direction);
        direction.setPadding(0,dp(7),0,dp(20));
        action=button("",this::toggleReading);
        action.setBackground(ripple(GREEN,24,0));
        action.setTextColor(PAPER);
        action.setTextSize(16);
        action.setMinWidth(dp(148));
        body.addView(action,new LinearLayout.LayoutParams(-2,-2));
        hero.addView(body,new FrameLayout.LayoutParams(-1,-2));
        insert(content,hero,15);
        heroSubtitle=label("",13,MUTED,false);
        insert(content,heroSubtitle,10);

        insert(content,section("翻译引擎"),16);
        LinearLayout translation=card();
        insert(translation,segments(modes,new String[]{"智能在线","MyMemory","ML Kit 离线","Bergamot"},this::selectMode),0);
        modeValue=note(translation);
        divider(translation);
        languageEntry=setting(translation,"语言与语言包",false,()->openLanguages(online()?1:0));
        insert(content,translation,10);

        insert(content,section("识别引擎"),16);
        LinearLayout recognition=card();
        insert(recognition,segments(ocrModes,new String[]{"仅文字","ML Kit","Tesseract","PaddleOCR"},this::chooseOcr),0);
        ocrNote=note(recognition);
        insert(content,recognition,10);

        insert(content,section("权限状态"),16);
        LinearLayout permissions=card();
        permission=setting(permissions,"无障碍服务",true,()->{
            if(!SettingsStore.granted(this)) toggleReading();
            else startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        });
        share=setting(permissions,"屏幕共享 · 可选",false,this::startOrStopScreenShare);
        insert(content,permissions,10);
        insert(content,label("共享画面只在本机辅助跟随，可随时停止。",12,MUTED,false),8);
        home=scroll;
        ScrollView settingsScroll=new ScrollView(this);
        settingsScroll.setBackgroundColor(PAPER);
        LinearLayout settingsContent=column();
        settingsContent.setPadding(dp(18),dp(12),dp(18),dp(36));
        settingsScroll.addView(settingsContent);
        content=settingsContent;
        insert(content,header("设置",()->show(home)),0);
        LinearLayout controls=card();
        packEntry=setting(controls,"语言与语言包",true,()->openLanguages(2));
        fontValue=setting(controls,"译文字号",true,this::chooseFontSize);
        compareValue=setting(controls,"原文对照",true,()->toggle(SettingsStore.COMPARE,false));
        ballValue=setting(controls,"悬浮球",false,()->toggle(SettingsStore.BALL,true));
        insert(content,controls,16);
        insert(content, section("排版示例"), 23);
        LinearLayout preview = column();
        preview.setPadding(dp(14), dp(14), dp(14), dp(12));
        preview.setBackground(shape(WHITE, 22, LINE));

        LinearLayout browserBar = row();
        browserBar.setGravity(Gravity.CENTER_VERTICAL);
        Mark browserMark = new Mark();
        browserMark.setBackground(shape(0xff244b46, 8, Color.TRANSPARENT));
        browserBar.addView(browserMark, new LinearLayout.LayoutParams(dp(29), dp(29)));
        TextView browserTitle = label("旅行手记", 12, MUTED, true);
        LinearLayout.LayoutParams browserTitleParams = new LinearLayout.LayoutParams(0, -2, 1);
        browserTitleParams.leftMargin = dp(8);
        browserBar.addView(browserTitle, browserTitleParams);
        LinearLayout tabs = row();
        tabs.setPadding(dp(3), dp(3), dp(3), dp(3));
        tabs.setBackground(shape(0xff102026, 10, Color.TRANSPARENT));
        originalTab = tab("原文", false);
        translatedTab = tab("译文", true);
        tabs.addView(originalTab);
        tabs.addView(translatedTab);
        browserBar.addView(tabs);
        preview.addView(browserBar, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout article = column();
        article.setPadding(dp(12), dp(12), dp(12), dp(12));
        article.setBackground(shape(0xff102026, 13, Color.TRANSPARENT));
        previewTitle = label("", 19, INK, true);
        previewText = label("", 13, MUTED, false);
        previewText.setLineSpacing(dp(4), 1);
        article.addView(previewTitle);
        insert(article, previewText, 5);
        insert(preview, article, 11);
        insert(content, preview, 9);
        syncPreview();

        controls=card();
        insert(content,section("服务与工具"),20);
        azureGroup = column();
        azureValue = setting(azureGroup, "微软翻译", true, () -> chooseOnlineProvider(false));
        baiduValue = setting(azureGroup, "百度翻译（英译中）", true, () -> chooseOnlineProvider(true));
        controls.addView(azureGroup);
        if (Build.VERSION.SDK_INT >= 33) {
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
        settingsPage=settingsScroll;
        root=column();
        show(home);
        return root;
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
        boolean bergamot=mode()==3;
        boolean available=bergamot && packs().complete(source,target);
        TranslationEngine.State current = bergamot ? engine.bergamotState() : engine.stateFor(source, target, online);
        TranslationEngine.State model = engine.stateFor(source, target, false);
        boolean limited = online && engine.onlineThrottled();
        direction.setText((online ? "自动识别" : SettingsStore.name(source)) + "  →  " + SettingsStore.name(target));
        status.setText(!granted ? "待授权" : !active ? "已暂停" : switch (current) {
            case READY -> limited && model!=TranslationEngine.State.READY ? "在线限流" : "正在翻译";
            case ERROR -> online ? "在线服务异常" : "语言包不可用";
            default -> "准备中";
        });
        permission.setText(granted ? "已授权  ›" : "去授权  ›");
        permission.setTextColor(granted?GREEN:0xffffcf8a);
        action.setText(active ? "Ⅱ   暂停翻译" : "▶   启动翻译");
        heroSubtitle.setText(active ? switch (current) {
            case READY -> limited && model != TranslationEngine.State.READY
                    ? "在线服务已限流。准备离线模型后，可用于回退。" : "切换到其他应用，译文会随页面更新。";
            case ERROR -> limited ? "在线服务已限流。可下载离线语言包。"
                    : online ? "在线服务暂不可用，稍后自动重试。"
                    : modelErrorLabel(engine.modelError(source, target)) + "。可在语言包中重试。";
            default -> online ? "切换到其他应用即可开始在线翻译。"
                    : "正在准备设备端翻译模型，请保持网络连接。";
        } : online ? "无需密钥，待译文字会发送给在线服务。"
                : granted ? "开启后，切换到常用应用即可在原位阅读译文。"
                : "开启伴随翻译并授权一次，即可在正在使用的应用上翻译。");
        if(bergamot){
            if(!available){
                heroSubtitle.setText("打开语言与语言包，下载当前方向的模型。");
                if(active)status.setText("等待语言包");
            } else if(active && current==TranslationEngine.State.ERROR)
                heroSubtitle.setText("Bergamot 加载失败，点引擎重试或改用 ML Kit。");
            else if(active && current!=TranslationEngine.State.READY)heroSubtitle.setText("正在本机加载 Bergamot…");
            else if(!active)heroSubtitle.setText("已备好离线模型，翻译内容留在本机。");
        }
        if(bergamot && !available && !active) action.setText("查看所需语言包");
        action.setContentDescription(action.getText() + (granted ? "" : "，需要开启无障碍服务"));
        highlight(modes,mode());
        modeValue.setText(switch(mode()){
            case 1 -> "优先使用 MyMemory，失败时尝试已下载的语言包或备用服务。";
            case 3 -> BergamotPacks.route(source,target).size()==2 ? "离线翻译 · 经英语中转" : "离线翻译 · 只下载所选方向的语言包";
            case 2 -> "ML Kit 在本机翻译，首次使用需要下载语言包。";
            default -> "按可用性选用在线服务或本机语言包。";
        });
        int ocr=!SettingsStore.ocr(this)?0:prefs.getBoolean(SettingsStore.PADDLE,false)?3:prefs.getBoolean(SettingsStore.ENGLISH_OCR,false)?2:1;
        highlight(ocrModes,ocr);
        ocrNote.setText(switch(ocr){
            case 3 -> "zh".equals(source)||"en".equals(source)?"中英文图片用 PaddleOCR，无结果时改用 ML Kit。":"当前识字语言使用 ML Kit。PaddleOCR 支持中英文。";
            case 1 -> "图片识字支持中、日、韩及拉丁文字。";
            case 2 -> "en".equals(source) ? "英文图片用 Tesseract 识别，无结果时改用 ML Kit。" :
                    "Tesseract 仅用于英文图片。当前使用 ML Kit，可在语言页切换识字语言。";
            default -> "仅使用无障碍服务读取页面文字，不识别图片。";
        });
        String info=SettingsStore.name(target)+(model==TranslationEngine.State.READY?" · 离线就绪":
                model==TranslationEngine.State.DOWNLOADING?" · 下载中":!online?" · 待下载":"")+"  ›";
        if(bergamot)info=SettingsStore.name(target)+(available?" · 离线就绪":" · 待下载")+"  ›";
        languageEntry.setText(info);
        packEntry.setText(info);
        if(currentPage==languagePage && languagePage!=null) refreshLanguages();
        fontValue.setText(getString(R.string.font_scale_value, SettingsStore.fontScale(this)));
        azureGroup.setVisibility(mode()==0 ? View.VISIBLE : View.GONE);
        azureValue.setText(prefs.contains(SettingsStore.AZURE_KEY)
                && !prefs.getString(SettingsStore.AZURE_KEY, "").isEmpty() ? "已配置  ›" : "可选配置  ›");
        baiduValue.setText(!prefs.getString(SettingsStore.BAIDU_APP_ID, "").isEmpty()
                && !prefs.getString(SettingsStore.BAIDU_KEY, "").isEmpty() ? "已配置  ›" : "可选配置  ›");
        compareValue.setText(SettingsStore.compare(this) ? "开启" : "关闭");
        ballValue.setText(SettingsStore.ball(this) ? "显示" : "隐藏");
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
        if(mode()==3 && !SettingsStore.active(this) && !packs().complete(SettingsStore.source(this),SettingsStore.target(this))){
            openLanguages(2);return;
        }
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
        engine.prepare(this,SettingsStore.source(this), SettingsStore.target(this), SettingsStore.online(this), force);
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

    private LinearLayout languagePage;
    private final TextView[] languageTabs=new TextView[3];
    private TextView packInfo, pairDownload;
    private EditText search;
    private int languageTab;
    private boolean checking, listFailed;
    private android.widget.ListView languages;
    private final java.util.ArrayList<String> filtered=new java.util.ArrayList<>();
    private void chooseLanguage(boolean source){openLanguages(source?0:1);}
    private void openLanguages(int tab){
        if(currentPage!=languagePage) returnPage=currentPage;
        languageTab=tab;
        viewingBergamot=mode()==3;
        languagePage=column();
        languagePage.setBackgroundColor(PAPER);
        languagePage.setPadding(dp(16),dp(10),dp(16),dp(6));
        LinearLayout h=header("语言与语言包",this::closeLanguages);
        TextView swap=button("⇄",()->setLanguages(SettingsStore.target(this),SettingsStore.source(this)));
        swap.setTextSize(21);
        swap.setContentDescription("交换原文和译文语言");
        h.addView(swap);
        insert(languagePage,h,0);
        LinearLayout tabs=segments(languageTabs,new String[]{"原文","译文","语言包"},i->{
            languageTab=i;
            refreshLanguages();
            languages.setSelection(0);
        });
        tabs.setBackground(shape(WHITE,18,LINE));
        insert(languagePage,tabs,14);
        packStrip=segments(packTabs,new String[]{"ML Kit","Bergamot"},index->{
            viewingBergamot=index==1;
            refreshLanguages();
            languages.setSelection(0);
        });
        insert(languagePage,packStrip,4);
        search=new EditText(this);
        search.setSingleLine(true);
        search.setHint("搜索中文名、当地名称或代码");
        search.setTextColor(INK);
        search.setHintTextColor(MUTED);
        search.setTextSize(14);
        search.setBackground(shape(WHITE,14,LINE));
        search.setPadding(dp(14),dp(9),dp(14),dp(9));
        search.setMinimumHeight(dp(48));
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        insert(languagePage,search,10);
        packInfo=label("",12,MUTED,false);
        packInfo.setPadding(dp(3),dp(8),dp(3),dp(8));
        insert(languagePage,packInfo,0);
        languages=new android.widget.ListView(this);
        languages.setDivider(new android.graphics.drawable.ColorDrawable(LINE));
        languages.setDividerHeight(1);
        languages.setVerticalScrollBarEnabled(false);
        languages.setAdapter(new LanguageRows());
        languages.setOnItemClickListener((parent,row,pos,id)->selectLanguage(filtered.get(pos)));
        languagePage.addView(languages,new LinearLayout.LayoutParams(-1,0,1));
        pairDownload=button("",()->{
            if(mode()==3 && languageTab!=2){
                languageTab=2;viewingBergamot=true;search.setText("");refreshLanguages();return;
            }
            if(showingDirections()){
                for(String p:BergamotPacks.route(SettingsStore.source(this),SettingsStore.target(this)))
                    if(!packs().ready(p))changeDirection(p);
                return;
            }
            if(listFailed){checkPacks();return;}
            engine.prepareOfflineModels(SettingsStore.source(this),SettingsStore.target(this),true);
            refreshLanguages();
        });
        insert(languagePage,pairDownload,6);
        search.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(android.text.Editable text){refreshLanguages();languages.setSelection(0);}
        });
        show(languagePage);
        languages.requestFocus();
        checkPacks();
    }
    private void checkPacks(){
        checking=true;
        listFailed=false;
        refreshLanguages();
        engine.listPacks(ok->{
            if(isDestroyed()) return;
            checking=false;
            listFailed=!ok;
            if(currentPage==languagePage) refreshLanguages();
        });
    }
    private void closeLanguages(){
        getSystemService(android.view.inputmethod.InputMethodManager.class)
                .hideSoftInputFromWindow(search.getWindowToken(),0);
        show(returnPage);
    }
    private void setLanguages(String from,String to){
        if(engine.deleting(from)||engine.deleting(to)){toast("正在删除语言包，请稍后再试");return;}
        prefs.edit().putString(SettingsStore.SOURCE,from).putString(SettingsStore.TARGET,to).apply();
        if(SettingsStore.active(this)) prepareActive(true);
        engine.checkOfflineModels(from,to);
        sync();
    }
    private final TextView[] packTabs=new TextView[2];
    private View packStrip;
    private boolean viewingBergamot;
    private boolean showingDirections(){return languageTab==2 && viewingBergamot;}
    private BergamotPacks packs(){return BergamotPacks.get(this);}
    private String directionName(String pair){
        return SettingsStore.name(pair.substring(0,2))+" → "+SettingsStore.name(pair.substring(2));
    }
    private void changeDirection(String pair){
        if(packs().busy(pair))return;
        boolean remove=packs().ready(pair);
        if(remove && mode()==3 && BergamotPacks.route(SettingsStore.source(this),SettingsStore.target(this)).contains(pair)){
            toast("当前翻译需要此模型，请先切换语言或引擎");return;
        }
        Runnable change=()->packs().change(pair,remove);
        if(remove)new AlertDialog.Builder(this).setTitle("删除 "+directionName(pair)+"？")
                .setMessage("经英语中转时也可能用到这个包。")
                .setPositiveButton("删除",(d,i)->change.run()).setNegativeButton("取消",null).show();
        else change.run();
    }
    private final BergamotPacks.Listener packListener=this::packChanged;
    private void packChanged(boolean progressOnly){
        if(isDestroyed())return;
        if(progressOnly){
            if(currentPage==languagePage && showingDirections())
                ((LanguageRows)languages.getAdapter()).notifyDataSetChanged();
            return;
        }
        if(mode()==3 && SettingsStore.active(this) && engine.bergamotState()==TranslationEngine.State.IDLE
                && packs().complete(SettingsStore.source(this),SettingsStore.target(this)))
            prepareActive(false);
        sync();
    }
    private void refreshDirections(String from,String to,String query){
        java.util.List<String> route=BergamotPacks.route(from,to);
        for(String p:packs().pairs())if(LanguageCatalog.matches(p.substring(0,2),query)
                ||LanguageCatalog.matches(p.substring(2),query))filtered.add(p);
        filtered.sort(java.util.Comparator.comparingInt(p->route.contains(p)?0:packs().ready(p)?1:2));
        packInfo.setText(filtered.isEmpty()?"没有匹配的方向":route.isEmpty()?"支持中、英、日、韩、法、德、西语":
                route.size()==2?"经英语中转，需要两个方向的语言包":"只下载要用的方向，下载后可离线翻译");
        ((LanguageRows)languages.getAdapter()).notifyDataSetChanged();
        long missing=0;
        boolean busy=false,failed=false;
        for(String p:route){
            if(!packs().ready(p))missing+=packs().size(p);
            busy|=packs().busy(p);
            failed|=packs().error(p);
        }
        pairDownload.setText(route.isEmpty()?"当前语言暂不支持 Bergamot":busy?"正在下载并校验…":
                missing==0?"当前方向已就绪":failed?"下载失败 · 点此重试":"下载当前所需语言包 · "+mb(missing));
        pairDownload.setEnabled(missing>0&&!busy);
    }
    private String mb(long bytes){return String.format(java.util.Locale.ROOT,"%.1f MB",bytes/1000000.0);}

    private void selectLanguage(String code){
        if(showingDirections()){changeDirection(code);return;}
        String from=SettingsStore.source(this),to=SettingsStore.target(this);
        if(engine.deleting(code)) return;
        if(languageTab!=2){
            if(languageTab==0) setLanguages(code,code.equals(to)?from:to);
            else setLanguages(code.equals(from)?to:from,code);
            closeLanguages();
            return;
        }
        if(checking||listFailed) return;
        if(engine.modelState(code)!=TranslationEngine.State.READY){
            engine.downloadModel(code,true);
        } else if(LanguageCatalog.removable(code,from,to)){
            new AlertDialog.Builder(this).setTitle("删除"+SettingsStore.name(code)+"语言包？")
                    .setMessage("删除后可重新下载。")
                    .setNegativeButton("取消",null).setPositiveButton("删除",(d,i)->
                        engine.removePack(this,code,ok->{if(!isDestroyed()) toast(ok?"已删除":"删除失败，请重试");})).show();
        } else toast("en".equals(code)?"英语由翻译引擎提供，无需下载":"当前选择的语言包受保护，请先切换语言");
    }
    private void refreshLanguages(){
        String from=SettingsStore.source(this),to=SettingsStore.target(this);
        highlight(languageTabs,languageTab);
        languageTabs[0].setText("原文\n"+SettingsStore.name(from));
        languageTabs[1].setText("译文\n"+SettingsStore.name(to));
        String q=search.getText().toString();
        packStrip.setVisibility(languageTab==2?View.VISIBLE:View.GONE);
        highlight(packTabs,viewingBergamot?1:0);
        filtered.clear();
        if(showingDirections()){refreshDirections(from,to,q);return;}
        int installed=0;
        for(String c:SettingsStore.CODES){
            if(engine.modelState(c)==TranslationEngine.State.READY && !"en".equals(c)) installed++;
            if(mode()==3 && languageTab!=2 && !java.util.Arrays.asList(BergamotPacks.LANGUAGES).contains(c)) continue;
            if(LanguageCatalog.matches(c,q)) filtered.add(c);
        }
        filtered.sort(java.util.Comparator.comparingInt(c->c.equals(from)?0:c.equals(to)?1:
                engine.modelState(c)==TranslationEngine.State.READY?2:3));
        String hint=languageTab==2?"ML Kit  ·  已下载 "+installed+" 个语言包，英语无需下载":
                languageTab==0 && online()?"在线自动识别原文。这里选择图片识字和离线翻译的原文语言。":
                languageTab==0?"选择离线原文和图片识字语言":"选择要显示的译文语言";
        packInfo.setText(filtered.isEmpty()?"没有匹配的语言":checking?"正在检查本机语言包…":listFailed?"暂时无法查询已下载的语言包":hint);
        ((LanguageRows)languages.getAdapter()).notifyDataSetChanged();
        if(mode()==3 && languageTab!=2){
            pairDownload.setEnabled(true);
            pairDownload.setText("查看 Bergamot 语言包");
            return;
        }
        TranslationEngine.State state=engine.stateFor(from,to,false);
        pairDownload.setText(listFailed?"重新查询语言包":checking?"查询中…":switch(state){
            case READY -> "当前语言可离线翻译";
            case DOWNLOADING -> "正在下载当前语言包…";
            case ERROR -> modelErrorLabel(engine.modelError(from,to))+" · 重试";
            default -> "下载当前语言所需的包";
        });
        pairDownload.setEnabled(!checking && (listFailed || state==TranslationEngine.State.IDLE || state==TranslationEngine.State.ERROR));
    }
    private final class LanguageRows extends android.widget.BaseAdapter {
        public int getCount(){return filtered.size();}
        public String getItem(int i){return filtered.get(i);}
        public long getItemId(int i){return i;}
        public View getView(int i, View old,android.view.ViewGroup parent){
            String code=getItem(i);
            String from=SettingsStore.source(MainActivity.this),to=SettingsStore.target(MainActivity.this);
            LinearLayout box=old==null?row():(LinearLayout)old;
            if(old==null){
                box.setGravity(Gravity.CENTER_VERTICAL);
                box.setPadding(dp(3),dp(11),dp(3),dp(11));
                TextView tag=label("",13,GREEN,true);
                tag.setGravity(Gravity.CENTER);
                tag.setBackground(shape(0xff203d3d,12,0));
                box.addView(tag,new LinearLayout.LayoutParams(dp(42),dp(42)));
                LinearLayout names=column();
                names.setPadding(dp(12),0,dp(6),0);
                names.addView(label("",16,INK,true));
                insert(names,label("",12,MUTED,false),3);
                box.addView(names,new LinearLayout.LayoutParams(0,-2,1));
                box.addView(label("",13,GREEN,true));
            }
            ((TextView)box.getChildAt(0)).setText(code.toUpperCase(java.util.Locale.ROOT));
            LinearLayout names=(LinearLayout)box.getChildAt(1);
            ((TextView)names.getChildAt(0)).setText(SettingsStore.name(code));
            ((TextView)names.getChildAt(1)).setText(LanguageCatalog.nativeName(code));
            TextView action=(TextView)box.getChildAt(2);
            if(showingDirections()){
                ((TextView)box.getChildAt(0)).setText(code.substring(0,2).toUpperCase(java.util.Locale.ROOT));
                ((TextView)names.getChildAt(0)).setText(directionName(code));
                ((TextView)names.getChildAt(1)).setText(mb(packs().size(code)));
                boolean inUse=mode()==3 && packs().ready(code) && BergamotPacks.route(from,to).contains(code);
                action.setText(inUse?"已选用":packs().status(code));
                return box;
            }
            boolean selected=code.equals(languageTab==0?from:to);
            action.setText(languageTab!=2?(selected?"已选":""):engine.deleting(code)?"删除中":checking||listFailed?"…":
                    switch(engine.modelState(code)){
                        case READY -> "en".equals(code)?"内置":LanguageCatalog.removable(code,from,to)?"已下载 · 删除":"已下载";
                        case DOWNLOADING -> "下载中";
                        case ERROR -> "失败 · 重试";
                        default -> "↓  下载";
                    });
            return box;
        }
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
        tab.setBackground(ripple(selected ? WHITE : 0xff102026, 8, Color.TRANSPARENT));
    }

    private TextView setting(LinearLayout box, String title, boolean line, Runnable open) {
        LinearLayout field = row();
        field.setGravity(Gravity.CENTER_VERTICAL);
        field.setPadding(dp(15), 0, dp(14), 0);
        field.addView(label(title, 15, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        TextView value = label("", 12, MUTED, true);
        value.setMaxWidth(dp(145));
        field.addView(value);
        field.setBackground(ripple(Color.TRANSPARENT, 15, Color.TRANSPARENT));
        field.setOnClickListener(view -> open.run());
        field.setMinimumHeight(dp(55));
        box.addView(field, new LinearLayout.LayoutParams(-1, -2));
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
        return new RippleDrawable(ColorStateList.valueOf(0x3387e3c2), shape(fill, radius, stroke),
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
        Mark() {
            super(MainActivity.this);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            int save = canvas.save();
            canvas.translate(getWidth() / 2f, getHeight() / 2f);
            float unit = Math.min(getWidth(), getHeight()) / 41f;
            canvas.scale(unit, unit);
            pen.setStrokeCap(Paint.Cap.ROUND);
            brackets(canvas, getWidth() < dp(35) ? GREEN : LIME, 9f, 1.75f, 4.2f);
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
