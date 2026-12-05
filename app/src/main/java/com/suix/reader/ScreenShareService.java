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
    static Runnable stateChanged, motionDetected;
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler worker;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private byte[] previous;
    private long lastFrame;
    private volatile boolean closed;
    private int dpi;
    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override public void onStop() { stopSelf(); }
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
                    main.post(() -> { if (!closed) { active=true; notifyState(); } });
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
        double scale = 320.0 / Math.max(width,height);
        int w = Math.max(1,(int)Math.round(width*scale)), h = Math.max(1,(int)Math.round(height*scale));
        if (reader != null && reader.getWidth()==w && reader.getHeight()==h) return;
        ImageReader next=ImageReader.newInstance(w,h,PixelFormat.RGBA_8888,2);
        try {
            next.setOnImageAvailableListener(this::readFrame,worker);
            if (display == null) {
                display=projection.createVirtualDisplay("轻译滚动检测",w,h,dpi,DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,next.getSurface(),null,worker);
                if(display==null) throw new IllegalStateException();
            } else { display.resize(w,h,dpi); display.setSurface(next.getSurface()); }
        } catch(RuntimeException failure) { next.close(); throw failure; }
        ImageReader old=reader; reader=next; previous=null;
        if(old!=null) old.close();
    }

    private void readFrame(ImageReader source) {
        if (closed || source!=reader) return;
        try(Image image=source.acquireLatestImage()) {
            long now=SystemClock.uptimeMillis();
            if(image==null || now-lastFrame<32) return;
            Image.Plane plane=image.getPlanes()[0]; ByteBuffer data=plane.getBuffer();
            byte[] sample=new byte[FrameMotion.WIDTH*FrameMotion.HEIGHT];
            for(int y=0;y<FrameMotion.HEIGHT;y++) for(int x=0;x<FrameMotion.WIDTH;x++) {
                int pos=y*image.getHeight()/FrameMotion.HEIGHT*plane.getRowStride()+x*image.getWidth()/FrameMotion.WIDTH*plane.getPixelStride();
                sample[y*FrameMotion.WIDTH+x]=(byte)(((data.get(pos)&255)+2*(data.get(pos+1)&255)+(data.get(pos+2)&255))/4);
            }
            DiagnosticsRecorder.INSTANCE.sampledScreenFrame();
            if(previous!=null && now-lastFrame<200 && FrameMotion.scrolls(previous,sample)) {
                main.post(() -> { if(!closed && SystemClock.uptimeMillis()-now<150 && motionDetected!=null) motionDetected.run(); });
            }
            previous=sample;lastFrame=now;
        } catch(IllegalStateException ignored) { previous=null; }
    }
    private static void notifyState() { if(stateChanged!=null) stateChanged.run(); }
    @Override public void onDestroy() {
        closed=true;active=false;notifyState();
        if(worker!=null) worker.post(() -> {
            if(display!=null) display.release();
            if(reader!=null) reader.close();
            previous=null;
            if(projection!=null) { projection.unregisterCallback(callback); projection.stop(); }
            thread.quitSafely();
        });
        else if(projection!=null) projection.stop();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
