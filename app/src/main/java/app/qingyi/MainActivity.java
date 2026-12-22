package app.qingyi;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import app.qingyi.capture.Privacy;
import app.qingyi.translation.*;
import java.net.MalformedURLException;
import java.util.*;

public final class MainActivity extends Activity {
    private SharedPreferences prefs;
    private Button target, action;
    private CheckBox online;
    private TextView status, help;
    private EditText endpoint, model, token;
    private LinearLayout settings, api;
    private String selected;
    private boolean loading, foreground;
    private int page, ink, accent, muted, card;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setDecorFitsSystemWindows(false);
        boolean dark = getResources().getConfiguration().isNightModeActive();
        page = dark ? 0xff111d1b : 0xfff4f7f4;
        ink = dark ? 0xffe7f5ef : 0xff112f2b;
        muted = dark ? 0xffb2c7c2 : 0xff516a64;
        accent = dark ? 0xff8de5c4 : 0xff00684f;
        card = dark ? 0xff1e302c : Color.WHITE;
        prefs = getSharedPreferences("reading",MODE_PRIVATE);
        selected = prefs.getString("package","");
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(page);
        scroll.setOnApplyWindowInsetsListener((v,insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
            v.setPadding(safe.left,safe.top,safe.right,safe.bottom);
            return insets;
        });
        LinearLayout column = column();
        column.setPadding(dp(24),dp(32),dp(24),dp(28));
        scroll.addView(column);
        LinearLayout brand = new LinearLayout(this);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_leaf);
        brand.addView(mark,dp(44),dp(44));
        TextView name = label("轻译",28,ink);
        name.setPadding(dp(12),0,0,0);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        brand.addView(name);
        add(column,brand,4);
        add(column,label("英文  →  简体中文",17,muted),18);
        status = label("",14,accent);
        add(column,status,6);

        settings = column();
        settings.setPadding(dp(18),dp(18),dp(18),dp(18));
        settings.setBackground(pill(card,20));
        add(column,settings,26);
        add(settings,label("阅读应用",14,muted),0);
        target = button("",ink,page);
        target.setOnClickListener(v -> choose());
        add(settings,target,8);
        online = new CheckBox(this);
        online.setText(R.string.custom_api);
        online.setTextColor(ink);
        online.setMinHeight(dp(48));
        add(settings,online,14);
        api = column();
        SharedPreferences legacy = getSharedPreferences("s",MODE_PRIVATE);
        endpoint = field("HTTPS 接口地址",prefs.getString("url",legacy.getString("url","")));
        model = field("模型名称",prefs.getString("model",legacy.getString("model","")));
        token = field("API 密钥（仅本次）","");
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        add(api,endpoint,0); add(api,model,4); add(api,token,4);
        add(settings,api,0);
        help = label("",14,muted);
        add(settings,help,8);
        online.setOnCheckedChangeListener((v,on) -> mode(on));
        mode(false);
        action = button("",page,accent);
        action.setOnClickListener(v -> startOrStop());
        add(column,action,24);
        add(column,label("阅读时仍在原应用操作。返回轻译可停止，锁屏会结束本次翻译。",14,muted),16);
        add(column,label(getString(R.string.disclosure),13,muted),14);
        setContentView(scroll);
    }

    @Override public void onAttachedToWindow() {
        super.onAttachedToWindow();
        // PhoneWindow may have no DecorView before setContentView on a cold start.
        boolean dark = getResources().getConfiguration().isNightModeActive();
        WindowInsetsController bars = getWindow().getDecorView().getWindowInsetsController();
        if (bars != null) bars.setSystemBarsAppearance(
                dark ? 0 : WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        update();
    }
    @Override protected void onPause() {
        foreground = false;
        super.onPause();
    }
    private void mode(boolean on) {
        api.setVisibility(on ? View.VISIBLE : View.GONE);
        if (!on) token.setText("");
        help.setText(on ? "兼容 Chat Completions。仅在确认后将英文段落发给指定服务，可能产生费用。"
                : "设备端翻译 · Google 翻译提供支持\n首次使用需联网下载语言模型，约 30 MB。");
    }

    private void update() {
        OverlayService service = OverlayService.connected;
        ReadingSession current = service == null ? null : service.session;
        String title = "";
        try {
            if (!selected.isEmpty()) title = getPackageManager()
                    .getApplicationInfo(selected,0).loadLabel(getPackageManager()).toString();
        } catch (PackageManager.NameNotFoundException missing) { selected = ""; }
        target.setText(selected.isEmpty() ? "选择一个应用  ›" : title+"   ›");
        settings.setVisibility(current != null || loading ? View.GONE : View.VISIBLE);
        status.setText(loading ? "准备本地翻译模型…" : current != null ? current.status()
                : service == null ? "尚未开启无障碍服务" : "已就绪");
        action.setEnabled(!loading);
        action.setText(loading ? "正在准备…" : current != null ? "停止翻译" :
                service == null ? "开启无障碍服务" : "开始阅读");
    }

    private void choose() {
        PackageManager pm = getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = new ArrayList<>(pm.queryIntentActivities(intent,0));
        apps.sort(new ResolveInfo.DisplayNameComparator(pm));
        Map<String,String> options = new LinkedHashMap<>();
        for (ResolveInfo app : apps) {
            String pkg = app.activityInfo.packageName;
            if (pkg.equals(getPackageName()) || Privacy.excluded(pkg) || !app.activityInfo.exported) continue;
            options.put(pkg,app.loadLabel(pm)+"\n"+pkg);
        }
        String[] keys = options.keySet().toArray(new String[0]);
        new AlertDialog.Builder(this).setTitle("只翻译这个应用")
                .setItems(options.values().toArray(new String[0]),(d,i) -> {
                    selected = keys[i];
                    prefs.edit().putString("package",selected).apply();
                    update();
                }).setNegativeButton("取消",null).show();
    }

    private void startOrStop() {
        OverlayService service = OverlayService.connected;
        if (service == null) {
            new AlertDialog.Builder(this).setTitle("允许轻译读取屏幕内容")
                    .setMessage(R.string.disclosure).setNegativeButton("取消",null)
                    .setPositiveButton("去设置",(d,i) -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
                    .show();
            return;
        }
        if (service.session != null) {
            service.stopReading();
            update();
            return;
        }
        if (selected.isEmpty()) { choose(); return; }
        if (Privacy.excluded(selected)) { message("请选择普通阅读应用"); return; }
        if (!online.isChecked()) {
            new AlertDialog.Builder(this).setTitle("在设备上翻译")
                    .setMessage("只读取 "+selected+" 的可见文字并在本机取色。联网准备 Google 翻译模型后，正文在设备上翻译。")
                    .setNegativeButton("取消",null).setPositiveButton("同意并开始",(d,i) -> prepare()).show();
            return;
        }
        String address = value(endpoint), modelName = value(model);
        ChatEngine engine;
        try { engine = new ChatEngine(address,modelName,value(token)); }
        catch (MalformedURLException invalid) { message("请填写完整的 HTTPS 地址、模型和密钥"); return; }
        AlertDialog consent = new AlertDialog.Builder(this).setTitle("允许本次在线翻译？")
                .setMessage("将读取 "+selected+" 的界面并在本机取色，英文段落会发送至\n\n"+address+
                        "\n\n敏感内容识别存在遗漏。请勿在含隐私信息的页面使用。")
                .setNegativeButton("取消",(d,i) -> engine.close())
                .setPositiveButton("允许并开始",(d,i) -> {
                    token.setText("");
                    prefs.edit().putString("url",address).putString("model",modelName).apply();
                    launch(engine);
                }).create();
        consent.setOnCancelListener(d -> engine.close());
        consent.show();
    }

    private void prepare() {
        loading = true;
        update();
        LocalEngine engine = new LocalEngine();
        engine.prepare(success -> {
            loading = false;
            if (isDestroyed() || isFinishing() || !foreground || !success) {
                engine.close();
                if (!isDestroyed()) {
                    update();
                    if (!success) message("模型未能下载，请检查网络后重试");
                }
            } else { launch(engine); }
        });
    }
    private void launch(Engine engine) {
        OverlayService service = OverlayService.connected;
        Intent intent = getPackageManager().getLaunchIntentForPackage(selected);
        if (service == null || intent == null) {
            engine.close();
            message("请检查无障碍服务和阅读应用");
        } else {
            service.startReading(selected,engine);
            try { startActivity(intent); }
            catch (ActivityNotFoundException | SecurityException unavailable) {
                service.stopReading();
                message("无法打开所选应用");
            }
        }
        update();
    }

    private void message(String s) { Toast.makeText(this,s,Toast.LENGTH_LONG).show(); }
    private String value(EditText edit) { return edit.getText().toString().trim(); }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }
    private void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1,-2);
        p.topMargin = dp(top);
        parent.addView(child,p);
    }
    private GradientDrawable pill(int color, int radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color); bg.setCornerRadius(dp(radius));
        return bg;
    }
    private TextView label(String text, int size, int color) {
        TextView view = new TextView(this);
        view.setText(text); view.setTextSize(size); view.setTextColor(color);
        view.setLineSpacing(dp(3),1);
        return view;
    }
    private Button button(String text, int color, int bg) {
        Button view = new Button(this);
        view.setText(text); view.setTextSize(17); view.setTextColor(color);
        view.setMinHeight(dp(54)); view.setBackground(pill(bg,15));
        view.setAllCaps(false); view.setElevation(0);
        return view;
    }
    private EditText field(String hint, String initial) {
        EditText edit = new EditText(this);
        edit.setTextColor(ink); edit.setHintTextColor(muted); edit.setSingleLine();
        edit.setSaveEnabled(false); edit.setTextSize(15); edit.setMinHeight(dp(48));
        edit.setHint(hint); edit.setText(initial);
        return edit;
    }
}
