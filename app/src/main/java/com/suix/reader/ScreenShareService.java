package com.suix.reader;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.*;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.widget.Toast;
import java.nio.ByteBuffer;

/** User-authorized, volatile motion samples. Pixel buffers never leave this service. */
public final class ScreenShareService extends Service {
    static boolean active;
    static Runnable stateChanged, motionDetected, referenceRequested;
    static long shareGeneration;
    private static java.util.function.Consumer<Reference> referencePublished;
    static boolean publishReference(Reference next) {
        if (next == null) return false;
        Reference old = reference;
        if (sameWindow(old, next) && old.at >= next.at) return false;
        reference = next;
        if (referencePublished != null) referencePublished.accept(next);
        return true;
    }
    interface FlowListener { void step(int epoch, int window, long from, long to, float dy); }
    static FlowListener flowListener;
    record Reference(int epoch, int window, int width, int height, long at,
                     int left, int top, int right, int bottom, byte[] pixels, int[] occluded) {
        Reference(int epoch, int window, int width, int height, long at,
                  int left, int top, int right, int bottom, byte[] pixels) {
            this(epoch, window, width, height, at, left, top, right, bottom, pixels, null);
        }
    }
    static volatile Reference reference;
    private static volatile long sourceFence;
    static void clearReference() { reference = null; sourceFence++; }
    private final ShareBootstrap.FrameHistory history = new ShareBootstrap.FrameHistory();
    private long sampledFence = -1;

    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler worker;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private byte[] previous;
    private final OpenCvMotion optical = new OpenCvMotion();
    private long lastFrame, previousAt, verifiedAt, lastReferenceRequest, fastUntil;
    private int rawWidth, rawHeight;
    private Reference calibrated, previousReference;
    private boolean sourceVisible = true;
    private volatile boolean closed;
    private final java.util.function.Consumer<Reference> bufferedCheck = next -> {
        Handler destination = worker;
        if (destination != null && !closed) destination.post(() -> matchBufferedReference(next));
    };
    private int dpi;
    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override public void onStop() { stopSelf(); }
        @Override public void onCapturedContentVisibilityChanged(boolean visible) {
            sourceVisible = visible;
            if (!visible) resetSamples();
        }
        @Override public void onCapturedContentResize(int width, int height) {
            if (!closed && display != null && width > 0 && height > 0) {
                try { resize(width,height); } catch (RuntimeException failure) { stopSelf(); }
            }
        }
    };

    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null || "stop".equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }
        if (projection != null) return START_NOT_STICKY;
        try {
            NotificationManager notifications = getSystemService(NotificationManager.class);
            notifications.createNotificationChannel(new NotificationChannel("screen_motion","屏幕共享",NotificationManager.IMPORTANCE_LOW));
            PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this,ScreenShareService.class).setAction("stop"),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification note = new Notification.Builder(this,"screen_motion").setSmallIcon(R.drawable.ic_tile)
                    .setContentTitle("轻译正在使用屏幕共享").setContentText("在本机检测阅读画面的滚动")
                    .setOngoing(true).addAction(new Notification.Action.Builder(null,"停止共享",stop).build()).build();
            if (Build.VERSION.SDK_INT >= 29) startForeground(21,note,ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            else startForeground(21,note);
            if (!SettingsStore.active(this)) {
                stopSelf();
                return START_NOT_STICKY;
            }
            Intent token = intent.getParcelableExtra("grant");
            if (token == null) throw new IllegalArgumentException();
            projection = getSystemService(MediaProjectionManager.class).getMediaProjection(Activity.RESULT_OK,token);
            if (projection == null) throw new IllegalStateException();
            thread = new HandlerThread("Qingi screen motion"); thread.start(); worker = new Handler(thread.getLooper());
            projection.registerCallback(callback,worker);
            DisplayMetrics metrics = new DisplayMetrics();
            getSystemService(WindowManager.class).getDefaultDisplay().getRealMetrics(metrics);
            dpi = metrics.densityDpi;
            worker.post(() -> {
                if (closed) return;
                try {
                    resize(metrics.widthPixels,metrics.heightPixels);
                    main.post(() -> {
                        if (closed) return;
                        shareGeneration++;
                        referencePublished = bufferedCheck;
                        active=true;
                        notifyState();
                        if (referenceRequested != null) referenceRequested.run();
                    });
                } catch (RuntimeException failure) { main.post(this::failed); }
            });
        } catch (RuntimeException failure) { failed(); }
        return START_NOT_STICKY;
    }

    private void failed() {
        Toast.makeText(this,"无法启动屏幕共享，请重新授权",Toast.LENGTH_SHORT).show();
        stopSelf();
    }

    private void resize(int width,int height) {
        if (rawWidth != width || rawHeight != height) resetSamples();
        rawWidth = width; rawHeight = height;
        int w = FrameSampling.rasterSize(width,height), h = FrameSampling.rasterSize(height,width);
        if (reader != null && reader.getWidth()==w && reader.getHeight()==h) return;
        ImageReader next=ImageReader.newInstance(w,h,PixelFormat.RGBA_8888,2);
        try {
            next.setOnImageAvailableListener(this::readFrame,worker);
            if (display == null) {
                display=projection.createVirtualDisplay("轻译滚动检测",w,h,dpi,DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,next.getSurface(),null,worker);
                if(display==null) throw new IllegalStateException();
            } else { display.resize(w,h,dpi); display.setSurface(next.getSurface()); }
        } catch(RuntimeException failure) { next.close(); throw failure; }
        ImageReader old=reader; reader=next; previous=null; calibrated=null; verifiedAt=0;
        if(old!=null) old.close();
    }

    private void resetSamples() {
        history.clear();
        previous = null;
        previousReference = calibrated = null;
        previousAt = verifiedAt = 0;
    }

    private void readFrame(ImageReader source) {
        if (closed || source!=reader) return;
        try(Image image=source.acquireLatestImage()) {
            long now=SystemClock.uptimeMillis();
            if(image==null || !sourceVisible || now-lastFrame < (now < fastUntil ? 14 : 28)) return;
            long fence = sourceFence;
            if (sampledFence != fence) {
                resetSamples();
                sampledFence = fence;
            }
            Image.Plane plane=image.getPlanes()[0]; ByteBuffer data=plane.getBuffer();
            int w=image.getWidth(), h=image.getHeight(), step=plane.getPixelStride(), stride=plane.getRowStride();
            byte[] sample=new byte[ContinuousMotion.WIDTH*ContinuousMotion.HEIGHT];
            for(int y=0;y<ContinuousMotion.HEIGHT;y++) for(int x=0;x<ContinuousMotion.WIDTH;x++) {
                int py=FrameSampling.center(y,h,ContinuousMotion.HEIGHT), px=FrameSampling.center(x,w,ContinuousMotion.WIDTH);
                int pos=py*stride+px*step;
                sample[y*ContinuousMotion.WIDTH+x]=FrameSampling.shade(data.get(pos)&255,data.get(pos+1)&255,data.get(pos+2)&255);
            }
            DiagnosticsRecorder.INSTANCE.sampledScreenFrame();
            long elapsed = SystemClock.elapsedRealtimeNanos();
            long stamp = VisualTrail.captureTime(image.getTimestamp(), elapsed, System.nanoTime());
            boolean timed = stamp != 0;
            if (fence != sourceFence) return;
            history.add(stamp, fence, sample);
            Reference ref = reference;
            DiagnosticsRecorder diag = DiagnosticsRecorder.INSTANCE;
            if (ref == null || rawWidth != ref.width || rawHeight != ref.height || !timed) {
                calibrated = null; verifiedAt = 0;
                diag.renderIssue(ref == null ? DiagnosticsRecorder.RenderIssue.FLOW_FRAME_NO_REFERENCE
                        : !timed ? DiagnosticsRecorder.RenderIssue.FLOW_FRAME_BAD_CLOCK
                        : DiagnosticsRecorder.RenderIssue.FLOW_FRAME_SIZE_MISMATCH, 1);
            } else if (ScrollFollow.current(ref.at, elapsed, 350) && calibrated != ref) {
                // Source identity still needs BOTH the broad and the local fingerprint.
                if (!ShareBootstrap.bufferCompatible(ref.at, stamp, elapsed)
                        || !calibrate(ref, sample, stamp, elapsed))
                    diag.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_FINGERPRINT_MISMATCH, 1);
            }
            if (!sameWindow(calibrated, ref) || !ScrollFollow.current(verifiedAt, elapsed, 15_000))
                demandReference(now);
            ContinuousMotion.Step motion = previous != null && now-lastFrame<66 ? ContinuousMotion.measure(previous,sample) : null;
            boolean sourceVerified = sameWindow(calibrated, ref) && ScrollFollow.current(verifiedAt, elapsed, 15000);
            boolean verified = sourceVerified && sameWindow(previousReference, ref)
                    && timed && previousAt > 0 && stamp > previousAt && stamp-previousAt <= 65_000_000L;
            Integer lk = verified && previous != null && now-lastFrame<66 && (motion == null || motion.rows()!=0)
                    ? optical.measure(previous,sample) : null;
            if (lk != null) {
                if (motion == null && lk != 0) {
                    diag.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_OPENCV_FALLBACK, 1);
                    motion = new ContinuousMotion.Step(lk, 10);
                } else if (motion != null) {
                    diag.renderIssue(Math.abs(lk-motion.rows()) <= 1
                            ? DiagnosticsRecorder.RenderIssue.FLOW_OPENCV_AGREE
                            : DiagnosticsRecorder.RenderIssue.FLOW_OPENCV_DISAGREE, 1);
                }
            }
            if (motion != null && (motion.rows() != 0 || verified)) {
                if (verified && motion.rows() != 0) fastUntil = now + 150;
                long prior = previousAt;
                int rows = motion.rows();
                float dy = rows * (float) rawHeight / ContinuousMotion.HEIGHT;
                main.post(() -> {
                    if (closed || sourceFence != fence || SystemClock.uptimeMillis()-now >= 70) return;
                    if (verified && sameWindow(reference, ref) && flowListener != null) {
                        flowListener.step(ref.epoch, ref.window, prior, stamp, dy);
                    } else if (rows != 0 && motionDetected != null) {
                        motionDetected.run();
                    }
                });
            }
            previous=sample;
            previousReference = sourceVerified ? ref : null;
            previousAt=timed ? stamp : 0;
            lastFrame=now;
        } catch(IllegalStateException ignored) { previous=null; }
    }
    private void demandReference(long now) {
        if (!ShareBootstrap.due(lastReferenceRequest, now)) return;
        lastReferenceRequest = now;
        main.post(() -> {
            if (!closed && active && referenceRequested != null) referenceRequested.run();
        });
    }

    private void matchBufferedReference(Reference next) {
        long now = SystemClock.elapsedRealtimeNanos();
        long fence = sourceFence;
        if (closed || !sourceVisible || next != reference || calibrated == next || sampledFence != fence
                || rawWidth != next.width || rawHeight != next.height) return;
        // Older frames must pass BOTH exact fingerprint tests. A matched
        // historical frame alone must never seed a displacement to "now".
        byte[] match = history.nearestMatch(next.at, now, fence, frame -> exactSource(next, frame));
        if (match != null && fence == sourceFence && next == reference) {
            acceptReference(next, now);
            previousReference = match == previous ? next : null;
            DiagnosticsRecorder.INSTANCE.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_BOOTSTRAP_BUFFER_MATCH, 1);
        }
    }

    private static boolean exactSource(Reference ref, byte[] frame) {
        return ContinuousMotion.sameSource(ref.pixels, frame, ref.occluded)
                && ContinuousMotion.sameSource(ref.pixels, frame, ref.left, ref.top, ref.right, ref.bottom, ref.occluded);
    }

    private boolean calibrate(Reference ref, byte[] frame, long stamp, long now) {
        if (!exactSource(ref, frame)) {
            if (Math.abs(ref.at - stamp) > 100_000_000L
                    || !ContinuousMotion.shiftedSource(ref.pixels, frame,
                            ref.left, ref.top, ref.right, ref.bottom, ref.occluded))
                return false;
            DiagnosticsRecorder.INSTANCE.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_SHIFT_MATCH, 1);
        }
        acceptReference(ref, now);
        return true;
    }

    private void acceptReference(Reference ref, long now) {
        calibrated = ref;
        verifiedAt = now;
        DiagnosticsRecorder.INSTANCE.renderIssue(DiagnosticsRecorder.RenderIssue.FLOW_SOURCE_VERIFIED, 1);
    }

    private static boolean sameWindow(Reference a, Reference b) {
        return a != null && b != null && a.epoch == b.epoch && a.window == b.window
                && a.width == b.width && a.height == b.height;
    }

    private static void notifyState() { if(stateChanged!=null) stateChanged.run(); }
    @Override public void onDestroy() {
        closed=true;active=false;shareGeneration++;clearReference();
        if (referencePublished == bufferedCheck) referencePublished = null;
        notifyState();
        if(worker!=null) worker.post(() -> {
            if(display!=null) display.release();
            if(reader!=null) reader.close();
            resetSamples();
            if(projection!=null) { projection.unregisterCallback(callback); projection.stop(); }
            optical.close();
            thread.quitSafely();
        });
        else if(projection!=null) projection.stop();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
