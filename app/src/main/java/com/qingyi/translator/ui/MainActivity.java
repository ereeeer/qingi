package com.qingyi.translator.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import com.qingyi.translator.metrics.AcceptanceMetrics;
import com.qingyi.translator.service.QingyiAccessibilityService;
import com.qingyi.translator.service.ScreenCaptureService;
import com.qingyi.translator.translation.SettingsRepository;

/**
 * 极简克制、开箱即用的「轻译」主控制台（自适应深浅色主题，无冗余工程按钮）。
 */
public final class MainActivity extends Activity {
    private static final int REQ_MEDIA_PROJECTION = 2001;

    private SettingsRepository settings;
    private TextView a11yStatusBadge;
    private TextView projectionStatusBadge;
    private TextView metricsSummaryView;
    private Button projectionActionBtn;
    private LinearLayout customApiPanel;
    private EditText apiUrlInput, apiKeyInput, apiModelInput;
    private boolean requestingSingleApp = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        settings = new SettingsRepository(this);
        setContentView(buildMinimalistUi());

        Runnable refresh = this::refreshStatusViews;
        QingyiAccessibilityService.setStatusObserver(refresh);
        ScreenCaptureService.setStatusObserver(refresh);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatusViews();
    }

    @Override
    protected void onDestroy() {
        QingyiAccessibilityService.setStatusObserver(null);
        ScreenCaptureService.setStatusObserver(null);
        super.onDestroy();
    }

    private View buildMinimalistUi() {
        boolean night = isNightMode();
        int bgPage = night ? 0xFF111318 : 0xFFF6F7F9;
        int bgCard = night ? 0xFF1A1E26 : 0xFFFFFFFF;
        int borderCard = night ? 0xFF2A303C : 0xFFE5E8EF;
        int textPrimary = night ? 0xFFF2F4F8 : 0xFF16181D;
        int textSecondary = night ? 0xFF9AA3B2 : 0xFF5E6675;
        int accent = 0xFF1E5EFF;

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(bgPage);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, dp(28), pad, dp(36));

        // 1. 品牌标题栏
        TextView title = new TextView(this);
        title.setText("轻译");
        title.setTextSize(28f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setTextColor(textPrimary);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("轻于操作 · 精于理解 · 自然于表达  (" + resolveVersionLabel() + ")");
        subtitle.setTextSize(13f);
        subtitle.setTextColor(textSecondary);
        subtitle.setPadding(0, dp(4), 0, dp(18));
        root.addView(subtitle);

        // 2. 核心启停与双通道授权卡
        LinearLayout coreCard = createCard(bgCard, borderCard);
        LinearLayout toggleRow = new LinearLayout(this);
        toggleRow.setOrientation(LinearLayout.HORIZONTAL);
        toggleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView toggleTitle = new TextView(this);
        toggleTitle.setText("开启原位自动翻译");
        toggleTitle.setTextSize(17f);
        toggleTitle.setTypeface(Typeface.DEFAULT_BOLD);
        toggleTitle.setTextColor(textPrimary);
        toggleRow.addView(toggleTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch masterSwitch = new Switch(this);
        masterSwitch.setChecked(settings.isTranslationEnabled());
        masterSwitch.setOnCheckedChangeListener((btn, checked) -> settings.setTranslationEnabled(checked));
        toggleRow.addView(masterSwitch);
        coreCard.addView(toggleRow);

        addDivider(coreCard, borderCard);

        a11yStatusBadge = new TextView(this);
        a11yStatusBadge.setTextSize(14f);
        a11yStatusBadge.setTextColor(textPrimary);
        coreCard.addView(a11yStatusBadge);

        Button a11yBtn = createStyledButton("1. 配置无障碍阅读服务", accent, 0xFFFFFFFF);
        a11yBtn.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = dp(8);
        btnLp.bottomMargin = dp(12);
        coreCard.addView(a11yBtn, btnLp);

        projectionStatusBadge = new TextView(this);
        projectionStatusBadge.setTextSize(13.5f);
        projectionStatusBadge.setTextColor(textSecondary);
        coreCard.addView(projectionStatusBadge);

        projectionActionBtn = createStyledButton("2. 开启无遮挡视觉跟滚（推荐选「单个应用」）",
                night ? 0xFF253047 : 0xFFEAF0FF, accent);
        projectionActionBtn.setOnClickListener(v -> toggleMediaProjection());
        LinearLayout.LayoutParams projLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        projLp.topMargin = dp(8);
        coreCard.addView(projectionActionBtn, projLp);
        root.addView(coreCard, cardLayoutParams());

        // 3. 翻译引擎选择卡
        LinearLayout engineCard = createCard(bgCard, borderCard);
        TextView engineHeader = new TextView(this);
        engineHeader.setText("翻译引擎");
        engineHeader.setTextSize(16f);
        engineHeader.setTypeface(Typeface.DEFAULT_BOLD);
        engineHeader.setTextColor(textPrimary);
        engineHeader.setPadding(0, 0, 0, dp(8));
        engineCard.addView(engineHeader);

        RadioGroup rg = new RadioGroup(this);
        RadioButton rbOffline = createRadio("本地离线优先（新装默认，零外传；ML Kit + 内置高频词库）", textPrimary, 102);
        RadioButton rbSmart = createRadio("智能在线 + 本地离线兜底（宽裕等待预算，零空白遮罩）", textPrimary, 101);
        RadioButton rbCustomAi = createRadio("自定义 AI 上下文引擎（仅支持 HTTPS；漏译仅本地补译）", textPrimary, 103);
        rg.addView(rbOffline);
        rg.addView(rbSmart);
        rg.addView(rbCustomAi);

        customApiPanel = buildCustomApiSubPanel(textPrimary, textSecondary, borderCard, accent);
        SettingsRepository.EngineMode currentMode = settings.getEngineMode();
        if (currentMode == SettingsRepository.EngineMode.OFFLINE_FIRST) rg.check(102);
        else if (currentMode == SettingsRepository.EngineMode.CUSTOM_AI_API) rg.check(103);
        else rg.check(101);
        customApiPanel.setVisibility(currentMode == SettingsRepository.EngineMode.CUSTOM_AI_API ? View.VISIBLE : View.GONE);

        rg.setOnCheckedChangeListener((group, checkedId) -> {
            SettingsRepository.EngineMode next = checkedId == 102
                    ? SettingsRepository.EngineMode.OFFLINE_FIRST
                    : checkedId == 103 ? SettingsRepository.EngineMode.CUSTOM_AI_API : SettingsRepository.EngineMode.SMART_ONLINE;
            settings.setEngineMode(next);
            customApiPanel.setVisibility(next == SettingsRepository.EngineMode.CUSTOM_AI_API ? View.VISIBLE : View.GONE);
        });
        engineCard.addView(rg);
        engineCard.addView(customApiPanel);
        root.addView(engineCard, cardLayoutParams());

        // 4. 跨进程真机试炼场与四项核心指标核验卡
        LinearLayout verifyCard = createCard(bgCard, borderCard);
        TextView verifyTitle = new TextView(this);
        verifyTitle.setText("真机跟滚试炼场与四项验收指标");
        verifyTitle.setTextSize(16f);
        verifyTitle.setTypeface(Typeface.DEFAULT_BOLD);
        verifyTitle.setTextColor(textPrimary);
        verifyCard.addView(verifyTitle);

        TextView verifyHint = new TextView(this);
        verifyHint.setText("在独立进程 (:benchmark) 中真实测试原生列表与 WebView 长文的慢滑、快甩、急停、反向及点击穿透。");
        verifyHint.setTextSize(12.5f);
        verifyHint.setTextColor(textSecondary);
        verifyHint.setPadding(0, dp(4), 0, dp(10));
        verifyCard.addView(verifyHint);

        Button openBenchmarkBtn = createStyledButton("打开跨进程跟滚试炼场", accent, 0xFFFFFFFF);
        openBenchmarkBtn.setOnClickListener(v -> startActivity(new Intent(this, ScrollBenchmarkActivity.class)));
        verifyCard.addView(openBenchmarkBtn);

        metricsSummaryView = new TextView(this);
        metricsSummaryView.setTextSize(12.5f);
        metricsSummaryView.setTypeface(Typeface.MONOSPACE);
        metricsSummaryView.setTextColor(textPrimary);
        metricsSummaryView.setPadding(0, dp(12), 0, dp(10));
        verifyCard.addView(metricsSummaryView);

        LinearLayout metricBtnRow = new LinearLayout(this);
        metricBtnRow.setOrientation(LinearLayout.HORIZONTAL);

        Button copyReportBtn = createStyledButton("复制报告", night ? 0xFF282E3A : 0xFFEEF1F6, textPrimary);
        copyReportBtn.setOnClickListener(v -> copyMetricsReport());
        metricBtnRow.addView(copyReportBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View spacer1 = new View(this);
        metricBtnRow.addView(spacer1, new LinearLayout.LayoutParams(dp(8), 1));

        Button copyCsvBtn = createStyledButton("复制 CSV", night ? 0xFF282E3A : 0xFFEEF1F6, textPrimary);
        copyCsvBtn.setOnClickListener(v -> copyScrollCsv());
        metricBtnRow.addView(copyCsvBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View spacer2 = new View(this);
        metricBtnRow.addView(spacer2, new LinearLayout.LayoutParams(dp(8), 1));

        Button resetMetricBtn = createStyledButton("清零重测", night ? 0xFF282E3A : 0xFFEEF1F6, textSecondary);
        resetMetricBtn.setOnClickListener(v -> {
            AcceptanceMetrics.INSTANCE.reset();
            refreshStatusViews();
        });
        metricBtnRow.addView(resetMetricBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        verifyCard.addView(metricBtnRow);
        root.addView(verifyCard, cardLayoutParams());

        scroll.addView(root);
        return scroll;
    }

    private LinearLayout buildCustomApiSubPanel(int textPrimary, int textSecondary, int border, int accent) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(10), 0, 0);

        apiUrlInput = createInput("API 地址 (仅允许 HTTPS，OpenAI /chat/completions 兼容)", settings.getCustomApiUrl(), textPrimary, textSecondary, false);
        apiModelInput = createInput("模型名称 (如 gpt-4o-mini / deepseek-chat)", settings.getCustomApiModel(), textPrimary, textSecondary, false);
        apiKeyInput = createInput("API Key (仅保存在本机私有存储)", settings.getCustomApiKey(), textPrimary, textSecondary, true);

        box.addView(apiUrlInput);
        box.addView(apiModelInput);
        box.addView(apiKeyInput);

        Button saveBtn = createStyledButton("保存自定义 AI 配置", accent, 0xFFFFFFFF);
        saveBtn.setOnClickListener(v -> {
            String url = apiUrlInput.getText().toString().trim();
            if (!url.isEmpty() && !url.toLowerCase(java.util.Locale.ROOT).startsWith("https://")) {
                Toast.makeText(this, "安全限制：自定义 AI 地址必须使用 https://", Toast.LENGTH_LONG).show();
                return;
            }
            settings.saveCustomApiConfig(
                    url,
                    apiKeyInput.getText().toString(),
                    apiModelInput.getText().toString()
            );
            Toast.makeText(this, "AI 引擎配置已保存", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        box.addView(saveBtn, lp);
        return box;
    }

    private void toggleMediaProjection() {
        if (ScreenCaptureService.isRunning()) {
            startService(new Intent(this, ScreenCaptureService.class).setAction(ScreenCaptureService.ACTION_STOP));
            return;
        }
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) return;
        Intent captureIntent;
        if (Build.VERSION.SDK_INT >= 34) {
            // 默认允许用户在 Android 14+ 弹窗中选择「单个应用」（天然不含无障碍悬浮层遮罩，零自污染！）
            captureIntent = mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice());
            requestingSingleApp = false; // 全屏与单应用均可自动兼容（动态掩码剔除始终兜底保护）
        } else {
            captureIntent = mpm.createScreenCaptureIntent();
            requestingSingleApp = false;
        }
        startActivityForResult(captureIntent, REQ_MEDIA_PROJECTION);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJECTION && resultCode == Activity.RESULT_OK && data != null) {
            Intent svc = new Intent(this, ScreenCaptureService.class)
                    .setAction(ScreenCaptureService.ACTION_START)
                    .putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
                    .putExtra(ScreenCaptureService.EXTRA_SINGLE_APP_HINT, requestingSingleApp);
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        }
    }

    private void refreshStatusViews() {
        boolean a11yOk = QingyiAccessibilityService.isConnected();
        a11yStatusBadge.setText(a11yOk
                ? "● 无障碍原位阅读服务：已激活（支持自动避让密码框与敏感页）"
                : "○ 无障碍原位阅读服务：未开启（点击下方按钮开启「轻译」）");
        a11yStatusBadge.setTextColor(a11yOk ? 0xFF159E58 : 0xFFD97706);

        boolean projOk = ScreenCaptureService.isRunning();
        projectionStatusBadge.setText(projOk
                ? "● 视觉亚像素跟滚通道：运行中（解决浏览器高速惯性滚动滞后）"
                : "○ 视觉亚像素跟滚通道：未开启（当前使用双哨兵无障碍模式，浏览网页建议开启）");
        projectionActionBtn.setText(projOk
                ? "停止视觉跟滚共享"
                : "2. 开启无遮挡视觉跟滚（推荐选「单个应用」）");

        metricsSummaryView.setText(AcceptanceMetrics.INSTANCE.formatCompactSummary());
    }

    private void copyMetricsReport() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            int vc = Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;
            String report = AcceptanceMetrics.INSTANCE.exportDiagnosticReport(
                    pi.versionName, vc, ScreenCaptureService.isRunning());
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("QingyiMetrics", report));
                Toast.makeText(this, "四项验收报告已复制到剪贴板", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {
        }
    }

    private void copyScrollCsv() {
        try {
            String csv = AcceptanceMetrics.INSTANCE.exportScrollReportCsv();
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("QingyiScrollCsv", csv));
                Toast.makeText(this, "scroll_report CSV 明细已复制到剪贴板", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {
        }
    }

    private String resolveVersionLabel() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            long vc = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            return "v" + pi.versionName + " · build " + vc;
        } catch (Throwable t) {
            return "v0.1.1";
        }
    }

    private LinearLayout createCard(int bgColor, int strokeColor) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        card.setPadding(p, p, p, p);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(dp(14));
        gd.setStroke(dp(1), strokeColor);
        card.setBackground(gd);
        return card;
    }

    private LinearLayout.LayoutParams cardLayoutParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        return lp;
    }

    private Button createStyledButton(String label, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextColor(textColor);
        b.setTextSize(14f);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(dp(10));
        b.setBackground(gd);
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        return b;
    }

    private RadioButton createRadio(String text, int color, int id) {
        RadioButton rb = new RadioButton(this);
        rb.setId(id);
        rb.setText(text);
        rb.setTextColor(color);
        rb.setTextSize(13.5f);
        rb.setPadding(dp(4), dp(6), dp(4), dp(6));
        return rb;
    }

    private EditText createInput(String hint, String value, int textColor, int hintColor, boolean secret) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(value);
        et.setTextColor(textColor);
        et.setHintTextColor(hintColor);
        et.setTextSize(13.5f);
        et.setSingleLine(true);
        if (secret) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        return et;
    }

    private void addDivider(LinearLayout parent, int color) {
        View v = new View(this);
        v.setBackgroundColor(color);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(12);
        parent.addView(v, lp);
    }

    private boolean isNightMode() {
        int mask = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mask == Configuration.UI_MODE_NIGHT_YES;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
