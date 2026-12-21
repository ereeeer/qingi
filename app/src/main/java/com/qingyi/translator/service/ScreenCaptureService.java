package com.qingyi.translator.service;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import com.qingyi.translator.R;
import com.qingyi.translator.tracking.StencilVisualOdometer;
import java.nio.ByteBuffer;

/**
 * 易失内存级屏幕运动采样服务（MediaProjection）：
 * 1. 兼容 Android 14+「单个应用」无自遮挡镜像与「整个屏幕」动态遮罩剔除模式；
 * 2. 双缓冲复用 180x400 亮度数组，零帧间堆内存分配、零磁盘落盘、零截图外传；
 * 3. 实时输出亚像素容器滚动增量至单一权威场景状态机。
 */
public final class ScreenCaptureService extends Service {
    public static final String ACTION_START = "com.qingyi.translator.SCREEN_START";
    public static final String ACTION_STOP = "com.qingyi.translator.SCREEN_STOP";
    public static final String EXTRA_RESULT_DATA = "result_data";
    public static final String EXTRA_SINGLE_APP_HINT = "single_app_hint";
    private static final String CHANNEL_ID = "qingyi_visual_odometer";
    private static final int NOTIFICATION_ID = 101;

    public interface MotionListener {
        void onVisualMotion(long frameNanos, float containerScrollDeltaYPx, boolean sceneCut);
        int[] queryExclusionMasksForFullScreenCapture();
        int queryViewportTopPx();
        int queryViewportBottomPx();
    }

    private static volatile boolean running = false;
    private static volatile MotionListener motionListener;
    private static volatile Runnable statusObserver;

    public static boolean isRunning() {
        return running;
    }

    public static void setMotionListener(MotionListener listener) {
        motionListener = listener;
    }

    public static void setStatusObserver(Runnable observer) {
        statusObserver = observer;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final StencilVisualOdometer odometer = new StencilVisualOdometer();
    private final byte[] bufferA = new byte[StencilVisualOdometer.RASTER_W * StencilVisualOdometer.RASTER_H];
    private final byte[] bufferB = new byte[StencilVisualOdometer.RASTER_W * StencilVisualOdometer.RASTER_H];
    private boolean useBufferA = true;
    private boolean hasPrevFrame = false;
    private int[] prevFrameMasks = new int[0];

    private HandlerThread workerThread;
    private Handler workerHandler;
    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private int screenWidth = 1080;
    private int screenHeight = 2400;
    private int densityDpi = 420;
    private volatile boolean singleAppCapture = false;
    private volatile boolean sourceVisible = true;
    private volatile boolean destroyed = false;
    private long lastProcessedUptimeMs = 0L;

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            stopSelf();
        }

        @Override
        public void onCapturedContentVisibilityChanged(boolean isVisible) {
            sourceVisible = isVisible;
            if (!isVisible) {
                hasPrevFrame = false;
            }
        }

        @Override
        public void onCapturedContentResize(int width, int height) {
            // Android 14+ 单应用捕获在窗口尺寸变化时会触发此回调
            if (!destroyed && width > 0 && height > 0) {
                hasPrevFrame = false;
            }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (mediaProjection != null) {
            return START_NOT_STICKY;
        }

        try {
            startForegroundWithNotification();
            Intent grantData = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent.class)
                    : intent.getParcelableExtra(EXTRA_RESULT_DATA);
            if (grantData == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            singleAppCapture = intent.getBooleanExtra(EXTRA_SINGLE_APP_HINT, false);

            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            mediaProjection = mpm.getMediaProjection(Activity.RESULT_OK, grantData);
            if (mediaProjection == null) {
                stopSelf();
                return START_NOT_STICKY;
            }

            DisplayMetrics dm = new DisplayMetrics();
            WindowManager wm = getSystemService(WindowManager.class);
            wm.getDefaultDisplay().getRealMetrics(dm);
            screenWidth = Math.max(320, dm.widthPixels);
            screenHeight = Math.max(480, dm.heightPixels);
            densityDpi = dm.densityDpi;

            workerThread = new HandlerThread("QingyiVisualOdometer");
            workerThread.start();
            workerHandler = new Handler(workerThread.getLooper());
            mediaProjection.registerCallback(projectionCallback, workerHandler);

            workerHandler.post(this::setupVirtualDisplay);
            running = true;
            notifyStatusChanged();
        } catch (Throwable t) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void setupVirtualDisplay() {
        if (destroyed || mediaProjection == null) return;
        int captureW = StencilVisualOdometer.RASTER_W * 2;
        int captureH = StencilVisualOdometer.RASTER_H * 2;
        imageReader = ImageReader.newInstance(captureW, captureH, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(this::onFrameAvailable, workerHandler);
        virtualDisplay = mediaProjection.createVirtualDisplay(
                "QingyiMotionTrack",
                captureW, captureH, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(), null, workerHandler
        );
    }

    private void onFrameAvailable(ImageReader reader) {
        if (destroyed) return;
        try (Image img = reader.acquireLatestImage()) {
            if (img == null || !sourceVisible) return;
            long nowMs = SystemClock.uptimeMillis();
            if (nowMs - lastProcessedUptimeMs < 11L) {
                return; // 最高约 90Hz 视觉采样，兼顾 120Hz 平滑度与极低功耗
            }
            lastProcessedUptimeMs = nowMs;

            long frameNanos = resolveMonotonicTimestamp(img.getTimestamp());
            byte[] curr = useBufferA ? bufferA : bufferB;
            byte[] prev = useBufferA ? bufferB : bufferA;
            extractGrayscaleRaster(img, curr);
            useBufferA = !useBufferA;

            MotionListener listener = motionListener;
            int[] currMasks = (!singleAppCapture && listener != null)
                    ? listener.queryExclusionMasksForFullScreenCapture()
                    : null;

            if (!hasPrevFrame) {
                hasPrevFrame = true;
                prevFrameMasks = currMasks == null ? new int[0] : currMasks;
                return;
            }

            if (listener != null) {
                int[] unionMasks = singleAppCapture ? null : mergeMasks(prevFrameMasks, currMasks);
                int vpTop = listener.queryViewportTopPx();
                int vpBottom = listener.queryViewportBottomPx();
                StencilVisualOdometer.OdometerReading reading = odometer.measure(
                        prev, curr, screenWidth, screenHeight, vpTop, vpBottom, unionMasks
                );
                if (reading.sceneCut() || (reading.valid() && Math.abs(reading.containerScrollDeltaYPx()) >= 0.01f)
                        || reading.valid()) {
                    float deltaY = reading.valid() ? reading.containerScrollDeltaYPx() : 0f;
                    boolean cut = reading.sceneCut();
                    mainHandler.post(() -> listener.onVisualMotion(frameNanos, deltaY, cut));
                }
            }
            prevFrameMasks = currMasks == null ? new int[0] : currMasks;
        } catch (Throwable ignored) {
            hasPrevFrame = false;
        }
    }

    private static void extractGrayscaleRaster(Image image, byte[] outRaster) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int imgW = image.getWidth();
        int imgH = image.getHeight();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();

        for (int ry = 0; ry < StencilVisualOdometer.RASTER_H; ry++) {
            int sy = Math.min(imgH - 1, (ry * imgH + (imgH >> 1)) / StencilVisualOdometer.RASTER_H);
            int rowOffset = sy * rowStride;
            int dstRow = ry * StencilVisualOdometer.RASTER_W;
            for (int rx = 0; rx < StencilVisualOdometer.RASTER_W; rx++) {
                int sx = Math.min(imgW - 1, (rx * imgW + (imgW >> 1)) / StencilVisualOdometer.RASTER_W);
                int pos = rowOffset + sx * pixelStride;
                int r = buf.get(pos) & 0xFF;
                int g = buf.get(pos + 1) & 0xFF;
                int b = buf.get(pos + 2) & 0xFF;
                outRaster[dstRow + rx] = (byte) ((r * 77 + g * 150 + b * 29) >> 8);
            }
        }
    }

    private static int[] mergeMasks(int[] a, int[] b) {
        int lenA = a == null ? 0 : a.length;
        int lenB = b == null ? 0 : b.length;
        if (lenA == 0) return b;
        if (lenB == 0) return a;
        int[] merged = new int[lenA + lenB];
        System.arraycopy(a, 0, merged, 0, lenA);
        System.arraycopy(b, 0, merged, lenA, lenB);
        return merged;
    }

    private static long resolveMonotonicTimestamp(long imageTimestampNanos) {
        long elapsedNanos = SystemClock.elapsedRealtimeNanos();
        if (imageTimestampNanos > 0 && Math.abs(elapsedNanos - imageTimestampNanos) < 2_000_000_000L) {
            return imageTimestampNanos;
        }
        return elapsedNanos;
    }

    private void startForegroundWithNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "轻译跟滚视觉采样", NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);

        PendingIntent stopIntent = PendingIntent.getService(
                this, 1, new Intent(this, ScreenCaptureService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );

        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile)
                .setContentTitle("轻译视觉跟滚已启用")
                .setContentText("仅在本机易失内存中计算滚动位移，零截图保存或上传")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "停止视觉跟滚", stopIntent).build())
                .build();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private static void notifyStatusChanged() {
        Runnable obs = statusObserver;
        if (obs != null) {
            new Handler(Looper.getMainLooper()).post(obs);
        }
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        running = false;
        notifyStatusChanged();
        if (workerHandler != null) {
            workerHandler.post(() -> {
                if (virtualDisplay != null) virtualDisplay.release();
                if (imageReader != null) imageReader.close();
                if (mediaProjection != null) {
                    mediaProjection.unregisterCallback(projectionCallback);
                    mediaProjection.stop();
                }
                if (workerThread != null) workerThread.quitSafely();
            });
        } else if (mediaProjection != null) {
            mediaProjection.stop();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
