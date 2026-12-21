package com.qingyi.translator.ui;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 独立进程 (:benchmark) 真机跟滚与交互穿透试炼场：
 * 运行在与无障碍翻译服务完全隔离的独立 Linux 进程中，100% 复现第三方外语 App 的跨进程 Binder 通信与
 * SurfaceFlinger 独立图层合成；同时提供「原生多色卡片列表」与「内置 WebView 吸顶长文」双模式对照。
 */
public final class ScrollBenchmarkActivity extends Activity {
    private static final String[][] FEED_CARDS = {
            {
                    "Why On-Device Real-Time Translation Feels Native Only When Motion Stays Monotonic",
                    "When you scroll an English article on a modern 120Hz display, the human eye instantly notices a two-pixel backward snap, while easily forgiving a smooth sixteen-millisecond trailing glide.",
                    "Traditional overlay tools poll dozens of accessibility nodes one by one across processes. Paragraphs stretch like an accordion, masks flicker between English and Chinese, and aggressive velocity prediction overshoots on every sudden stop."
            },
            {
                    "Hardware Compositor Architecture",
                    "Android renders each application inside an isolated BufferQueue managed by SurfaceFlinger. Respecting process boundaries keeps touch gestures, video playback, and animations completely untouched.",
                    "By anchoring every paragraph inside a rigid scroll-container document space and fusing unoccluded visual odometry with time-aligned sentinel checks, text stays welded to its card across slow drags, fast flings, and abrupt reversals."
            },
            {
                    "Context-Aware Natural Expression",
                    "Translating isolated UI buttons word-for-word turns simple actions into awkward riddles. Grouping screen elements with page context preserves tone, terminology, and concise Chinese phrasing.",
                    "Zero Blank Masks Under Slow Networks"
            },
            {
                    "Typography and Visual Harmony",
                    "Sampling card background gradients and ink contrast before mounting the mask lets translated paragraphs blend naturally into both daylight paper themes and deep midnight interfaces.",
                    "Online and AI engines receive generous timeout budgets while original text remains clearly legible and interactive, committing the replacement atomically on a single VSYNC frame once ready."
            },
            {
                    "Privacy by Structural Design",
                    "Password fields, recovery phrases, and secure banking windows are bypassed automatically before any pixel or node leaves volatile memory. Nothing is ever written to disk.",
                    "Web Compositor Inertial Fling Verification"
            }
    };

    private int passthroughTapCount = 0;
    private ScrollView nativeFeedScroll;
    private WebView webArticleView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("Qingyi Cross-Process Benchmark");

        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int bgPage = night ? 0xFF0F1217 : 0xFFF2F4F8;
        int bgHeader = night ? 0xFF181C24 : 0xFFFFFFFF;
        int textPrimary = night ? 0xFFF3F5F8 : 0xFF15181E;
        int textSecondary = night ? 0xFF98A1B0 : 0xFF5A6270;
        int accent = 0xFF1E5EFF;

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(bgPage);

        // 1. 静态吸顶顶栏（检验滚动译文滑入顶栏下方时是否被精确几何裁剪、绝不覆盖吸顶栏）
        LinearLayout stickyHeader = new LinearLayout(this);
        stickyHeader.setOrientation(LinearLayout.VERTICAL);
        stickyHeader.setBackgroundColor(bgHeader);
        stickyHeader.setPadding(dp(16), dp(16), dp(16), dp(12));

        TextView headerTitle = new TextView(this);
        headerTitle.setText("Global Tech Dispatch · Live Feed");
        headerTitle.setTextSize(17f);
        headerTitle.setTypeface(Typeface.DEFAULT_BOLD);
        headerTitle.setTextColor(textPrimary);
        stickyHeader.addView(headerTitle);

        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setGravity(Gravity.CENTER_VERTICAL);
        tabRow.setPadding(0, dp(10), 0, 0);

        Button btnNative = makePillButton("Native Feed", accent, 0xFFFFFFFF);
        Button btnWeb = makePillButton("Web Article", night ? 0xFF272D3A : 0xFFE6EAF2, textPrimary);
        Button btnTap = makePillButton("Tap Test", 0xFF159E58, 0xFFFFFFFF);

        btnNative.setOnClickListener(v -> switchTab(true, btnNative, btnWeb, accent, night, textPrimary));
        btnWeb.setOnClickListener(v -> switchTab(false, btnNative, btnWeb, accent, night, textPrimary));
        btnTap.setOnClickListener(v -> {
            passthroughTapCount++;
            Toast.makeText(this, "Clicked! Native touch intact (#" + passthroughTapCount + ")", Toast.LENGTH_SHORT).show();
        });

        tabRow.addView(btnNative, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabRow.addView(spaceView(dp(8)));
        tabRow.addView(btnWeb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabRow.addView(spaceView(dp(8)));
        tabRow.addView(btnTap, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        stickyHeader.addView(tabRow);
        page.addView(stickyHeader, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. 内容容器区（原生滚动流 vs WebView 网页渲染流）
        FrameLayout bodyContainer = new FrameLayout(this);
        nativeFeedScroll = buildNativeScrollFeed(night, textPrimary, textSecondary, accent);
        webArticleView = buildWebViewArticle(night);
        webArticleView.setVisibility(View.GONE);

        bodyContainer.addView(nativeFeedScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        bodyContainer.addView(webArticleView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        page.addView(bodyContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(page);
    }

    private ScrollView buildNativeScrollFeed(boolean night, int textPrimary, int textSecondary, int accent) {
        ScrollView sv = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        list.setPadding(p, p, p, dp(40));

        // 生成 15 张多风格外语卡片（含浅色纸感卡、暖色阅读卡、深色引用卡），足够测试高速长距快甩与急停
        for (int idx = 0; idx < 15; idx++) {
            String[] tpl = FEED_CARDS[idx % FEED_CARDS.length];
            boolean warmCard = (idx % 3 == 1) && !night;
            boolean darkFeatureCard = (idx % 4 == 3);

            int cardBg = darkFeatureCard ? 0xFF1D2433 : (warmCard ? 0xFFFFFBF0 : (night ? 0xFF1A1F29 : 0xFFFFFFFF));
            int titleColor = darkFeatureCard ? 0xFFF8FAFC : textPrimary;
            int bodyColor = darkFeatureCard ? 0xFFD0D8E8 : textSecondary;

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(16), dp(16), dp(16), dp(16));
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(cardBg);
            gd.setCornerRadius(dp(14));
            card.setBackground(gd);

            TextView head = new TextView(this);
            head.setText(tpl[0]);
            head.setTextSize(17.5f);
            head.setTypeface(Typeface.DEFAULT_BOLD);
            head.setTextColor(titleColor);
            card.addView(head);

            TextView p1 = new TextView(this);
            p1.setText(tpl[1]);
            p1.setTextSize(15f);
            p1.setLineSpacing(0f, 1.22f);
            p1.setTextColor(bodyColor);
            p1.setPadding(0, dp(10), 0, dp(8));
            card.addView(p1);

            TextView p2 = new TextView(this);
            p2.setText(tpl[2]);
            p2.setTextSize(14.5f);
            p2.setLineSpacing(0f, 1.22f);
            p2.setTextColor(bodyColor);
            p2.setPadding(0, 0, 0, dp(12));
            card.addView(p2);

            int cardNumber = idx + 1;
            Button actionBtn = makePillButton("Interactive Card Action · Tap to Verify Passthrough",
                    darkFeatureCard ? 0xFF2D3B55 : (night ? 0xFF253047 : 0xFFEBF1FF),
                    darkFeatureCard ? 0xFF93C5FD : accent);
            actionBtn.setOnClickListener(v -> Toast.makeText(
                    this, "Card #" + cardNumber + " button clicked cleanly!", Toast.LENGTH_SHORT).show());
            card.addView(actionBtn);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(14);
            list.addView(card, lp);
        }
        sv.addView(list);
        return sv;
    }

    private WebView buildWebViewArticle(boolean night) {
        WebView wv = new WebView(this);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(false);
        String bg = night ? "#12151C" : "#FFFFFF";
        String fg = night ? "#EAECEF" : "#1A1D24";
        String sub = night ? "#9EA7B8" : "#4A5262";
        String card = night ? "#1C212C" : "#F6F8FC";

        StringBuilder html = new StringBuilder(4096);
        html.append("<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>")
                .append("<style>body{margin:0;padding:16px;background:").append(bg).append(";color:").append(fg)
                .append(";font-family:sans-serif;line-height:1.55;}")
                .append(".box{background:").append(card).append(";padding:16px;border-radius:12px;margin-bottom:16px;}")
                .append("h2{font-size:19px;margin:0 0 10px 0;} p{font-size:15px;color:").append(sub).append(";margin:0 0 12px 0;}")
                .append("</style></head><body>");

        for (int i = 0; i < 10; i++) {
            String[] tpl = FEED_CARDS[i % FEED_CARDS.length];
            html.append("<div class='box'><h2>").append(tpl[0]).append("</h2>")
                    .append("<p>").append(tpl[1]).append("</p>")
                    .append("<p>").append(tpl[2]).append("</p></div>");
        }
        html.append("</body></html>");
        wv.loadDataWithBaseURL("https://benchmark.qingyi.local/", html.toString(), "text/html", "UTF-8", null);
        return wv;
    }

    private void switchTab(boolean showNative, Button btnNative, Button btnWeb, int accent, boolean night, int textPrimary) {
        nativeFeedScroll.setVisibility(showNative ? View.VISIBLE : View.GONE);
        webArticleView.setVisibility(showNative ? View.GONE : View.VISIBLE);
        int inactiveBg = night ? 0xFF272D3A : 0xFFE6EAF2;
        stylePill(btnNative, showNative ? accent : inactiveBg, showNative ? 0xFFFFFFFF : textPrimary);
        stylePill(btnWeb, !showNative ? accent : inactiveBg, !showNative ? 0xFFFFFFFF : textPrimary);
    }

    private Button makePillButton(String text, int bg, int fg) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextSize(12.5f);
        stylePill(b, bg, fg);
        b.setPadding(dp(10), dp(8), dp(10), dp(8));
        return b;
    }

    private void stylePill(Button b, int bg, int fg) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(dp(9));
        b.setBackground(gd);
        b.setTextColor(fg);
    }

    private View spaceView(int widthPx) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(widthPx, 1));
        return v;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
