package com.suix.reader;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.os.Build;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

final class FloatingControl {
    private final Context context;
    private final WindowManager windows;
    private final int size;
    private TextView ball;
    private View menu;
    private WindowManager.LayoutParams position;
    private float startX, startY;
    private int originX, originY;
    private boolean dragging;
    private Boolean paintedActive;
    private ValueAnimator snapAnimator;

    FloatingControl(Context context, WindowManager windows) {
        this.context = context;
        this.windows = windows;
        size = dp(48);
    }

    void show() {
        if (ball != null) {
            paint();
            return;
        }
        Point display = displaySize();
        TextView button = text("译");
        button.setTextSize(19);
        button.setGravity(Gravity.CENTER);
        button.setElevation(dp(3));
        button.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        WindowManager.LayoutParams p = params(size, size);
        p.x = SettingsStore.prefs(context).getBoolean("ball_position_left", false) ? dp(4)
                : Math.max(0, display.x - size - dp(4));
        p.y = (int) (display.y * SettingsStore.prefs(context).getFloat("ball_position_y", 0.56f));
        p.y = boundedY(p.y, display);
        GestureDetector gesture = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onSingleTapUp(MotionEvent event) {
                if (!dragging) button.performClick();
                return true;
            }
            @Override public void onLongPress(MotionEvent event) {
                if (!dragging) showMenu();
            }
        });
        button.setOnClickListener(view -> {
            if (SettingsStore.firstActivation(context) && SettingsStore.online(context)) {
                open("");
                return;
            }
            boolean active = SettingsStore.active(context);
            SettingsStore.setActive(context, !active);
            paint();
        });
        button.setOnLongClickListener(view -> {
            showMenu();
            return true;
        });
        button.setOnTouchListener((view, event) -> move(event, gesture));
        try {
            windows.addView(button, p);
            ball = button;
            position = p;
            paintedActive = null;
            paint();
        } catch (WindowManager.BadTokenException ignored) {
            // The accessibility service can be disconnected while attaching a window.
        }
    }

    private boolean move(MotionEvent event, GestureDetector gesture) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                cancelSnap();
                startX = event.getRawX();
                startY = event.getRawY();
                originX = position.x;
                originY = position.y;
                dragging = false;
            }
            case MotionEvent.ACTION_MOVE -> {
                float x = event.getRawX() - startX;
                float y = event.getRawY() - startY;
                if (dragging || Math.hypot(x, y) > ViewConfiguration.get(context).getScaledTouchSlop()) {
                    dragging = true;
                    Point display = displaySize();
                    position.x = Math.max(0, Math.min(display.x - size, originX + (int) x));
                    position.y = boundedY(originY + (int) y, display);
                    safeUpdateLayout(ball, position);
                }
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) snap();
            }
            default -> { }
        }
        gesture.onTouchEvent(event);
        return true;
    }

    private void snap() {
        if (ball == null || position == null) return;
        Point display = displaySize();
        boolean left = position.x + size / 2 < display.x / 2;
        int fromX = position.x;
        int targetX = left ? dp(4) : Math.max(0, display.x - size - dp(4));
        position.y = boundedY(position.y, display);
        cancelSnap();
        if (fromX == targetX) {
            safeUpdateLayout(ball, position);
        } else {
            ValueAnimator animator = ValueAnimator.ofInt(fromX, targetX);
            animator.setDuration(180);
            animator.setInterpolator(new DecelerateInterpolator(2f));
            animator.addUpdateListener(anim -> {
                if (ball == null || position == null) {
                    anim.cancel();
                    return;
                }
                position.x = (Integer) anim.getAnimatedValue();
                safeUpdateLayout(ball, position);
            });
            snapAnimator = animator;
            animator.start();
        }
        paintedActive = null;
        paint();
        SettingsStore.prefs(context).edit().putBoolean("ball_position_left", left)
                .putFloat("ball_position_y", (float) position.y / Math.max(1, display.y)).apply();
    }

    private void cancelSnap() {
        if (snapAnimator != null) {
            snapAnimator.cancel();
            snapAnimator = null;
        }
    }

    void adjust() {
        if (ball != null) {
            cancelSnap();
            dismissMenu();
            safeRemoveView(ball);
            ball = null;
            show();
        }
    }

    void hide() {
        cancelSnap();
        dismissMenu();
        if (ball != null) {
            safeRemoveView(ball);
            ball = null;
        }
    }

    private void paint() {
        if (ball == null) return;
        boolean active = SettingsStore.active(context);
        if (paintedActive != null && paintedActive == active) return;
        paintedActive = active;
        int color = active ? 0xff174236 : 0xff5d6b64;
        if (active && position != null) {
            boolean left = position.x + size / 2 < displaySize().x / 2;
            int compact = dp(28), inner = size - compact, vertical = inner / 2;
            // Keep a 48dp hit target but reduce the visible intrusion into the text column.
            ball.setBackground(new InsetDrawable(fill(color, compact), left ? 0 : inner,
                    vertical, left ? inner : 0, inner - vertical));
            ball.setGravity(Gravity.CENTER_VERTICAL | (left ? Gravity.LEFT : Gravity.RIGHT));
            ball.setPadding(left ? dp(6) : 0, 0, left ? 0 : dp(6), 0);
            ball.setTextSize(14);
            ball.setAlpha(0.74f);
        } else {
            ball.setBackground(fill(color, size));
            ball.setPadding(0, 0, 0, 0);
            ball.setGravity(Gravity.CENTER);
            ball.setTextSize(19);
            ball.setAlpha(1f);
        }
        ball.setTextColor(active ? 0xffe7f58d : 0xffffffff);
        ball.setContentDescription(active ? "暂停伴随翻译。长按打开设置" : "继续伴随翻译。长按打开设置");
    }

    private void showMenu() {
        if (ball == null || menu != null) return;
        FrameLayout backdrop = new FrameLayout(context);
        backdrop.setOnClickListener(view -> dismissMenu());
        LinearLayout sheet = new LinearLayout(context);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable panelBg = fill(0xf0132a28, dp(16));
        panelBg.setStroke(dp(1), 0x4487e3c2);
        sheet.setBackground(panelBg);
        sheet.setElevation(dp(8));
        sheet.setClickable(true);
        String from = SettingsStore.source(context);
        String to = SettingsStore.target(context);
        item(sheet, SettingsStore.name(from) + " ⇄ " + SettingsStore.name(to), () -> {
            SettingsStore.prefs(context).edit()
                    .putString(SettingsStore.SOURCE, to)
                    .putString(SettingsStore.TARGET, from)
                    .apply();
        });
        addInlineFontControl(sheet);
        item(sheet, SettingsStore.compare(context) ? "关闭原文对照" : "开启原文对照", () ->
                SettingsStore.prefs(context).edit().putBoolean(SettingsStore.COMPARE,
                        !SettingsStore.compare(context)).apply());
        item(sheet, "更多语言…", () -> open("language"));
        item(sheet, "打开轻译", () -> open(""));
        item(sheet, "隐藏悬浮球", () -> SettingsStore.prefs(context).edit()
                .putBoolean(SettingsStore.BALL, false).apply());
        Point display = displaySize();
        boolean left = position.x + size / 2 < display.x / 2;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(176), -2,
                Gravity.TOP | (left ? Gravity.LEFT : Gravity.RIGHT));
        lp.leftMargin = left ? size + dp(8) : 0;
        lp.rightMargin = left ? 0 : size + dp(8);
        lp.topMargin = Math.max(dp(20), Math.min(display.y - dp(310), position.y - dp(54)));
        backdrop.addView(sheet, lp);
        try {
            windows.addView(backdrop, params(-1, -1));
            menu = backdrop;
        } catch (WindowManager.BadTokenException ignored) {
            // The accessibility service can be disconnected while attaching a window.
        }
    }

    private void addInlineFontControl(LinearLayout sheet) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(2), dp(4), dp(2));
        TextView value = text(SettingsStore.fontScale(context) + "%");
        value.setGravity(Gravity.CENTER);
        value.setTextColor(0xff92e6c6);
        TextView smaller = inlineStepButton("A−", () -> adjustInlineFont(-10, value));
        TextView larger = inlineStepButton("A+", () -> adjustInlineFont(10, value));
        row.addView(smaller, new LinearLayout.LayoutParams(dp(44), dp(36)));
        row.addView(value, new LinearLayout.LayoutParams(0, dp(36), 1));
        row.addView(larger, new LinearLayout.LayoutParams(dp(44), dp(36)));
        sheet.addView(row, new LinearLayout.LayoutParams(-1, dp(42)));
    }

    private TextView inlineStepButton(String label, Runnable action) {
        TextView btn = text(label);
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(fill(0xff1e433c, dp(10)));
        btn.setOnClickListener(view -> action.run());
        return btn;
    }

    private void adjustInlineFont(int delta, TextView valueView) {
        int next = SettingsStore.stepFontScale(SettingsStore.fontScale(context), delta);
        SettingsStore.prefs(context).edit().putInt(SettingsStore.FONT_SCALE, next).apply();
        valueView.setText(next + "%");
    }

    private void item(LinearLayout sheet, String label, Runnable action) {
        TextView item = text(label);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(dp(10), 0, dp(8), 0);
        item.setOnClickListener(view -> {
            dismissMenu();
            action.run();
        });
        sheet.addView(item, new LinearLayout.LayoutParams(-1, dp(40)));
    }

    private void open(String panel) {
        Intent intent = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("panel", panel);
        context.startActivity(intent);
    }

    private void dismissMenu() {
        if (menu == null) return;
        safeRemoveView(menu);
        menu = null;
    }

    private void safeUpdateLayout(View view, WindowManager.LayoutParams lp) {
        if (view == null || lp == null) return;
        try {
            windows.updateViewLayout(view, lp);
        } catch (IllegalArgumentException ignored) {
            // The view may have detached while the accessibility service is stopping.
        }
    }

    private void safeRemoveView(View view) {
        if (view == null) return;
        try {
            windows.removeViewImmediate(view);
        } catch (IllegalArgumentException ignored) {
            // Already removed by WindowManager.
        }
    }

    private WindowManager.LayoutParams params(int width, int height) {
        WindowManager.LayoutParams result = new WindowManager.LayoutParams(width, height,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        result.gravity = Gravity.TOP | Gravity.LEFT;
        result.setTitle("轻译控制");
        return result;
    }

    private int boundedY(int y, Point display) {
        return Math.max(dp(24), Math.min(display.y - size - dp(24), y));
    }

    @SuppressWarnings("deprecation")
    private Point displaySize() {
        if (Build.VERSION.SDK_INT >= 30) {
            Rect bounds = windows.getCurrentWindowMetrics().getBounds();
            return new Point(bounds.width(), bounds.height());
        }
        Point size = new Point();
        windows.getDefaultDisplay().getSize(size);
        return size;
    }

    private TextView text(String label) {
        TextView view = new TextView(context);
        view.setText(label);
        view.setTextColor(0xffffffff);
        view.setTextSize(14);
        return view;
    }

    private GradientDrawable fill(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        return drawable;
    }

    private int dp(float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
