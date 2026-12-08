package com.suix.reader;

import java.util.ArrayList;
import java.util.List;
import org.opencv.android.OpenCVLoader;
import org.opencv.core.*;
import org.opencv.video.Video;

/** Optional second motion estimator, only run after target-only capture is verified. */
final class OpenCvMotion implements AutoCloseable {
    private Mat first, second;
    private MatOfPoint2f points, moved, back;
    private MatOfByte forwardStatus, backwardStatus;
    private MatOfFloat forwardError, backwardError;
    private boolean attempted, available;

    Integer measure(byte[] from, byte[] to) {
        try {
            if (!attempted) {
                attempted = true;
                if (OpenCVLoader.initLocal()) {
                    int w = ContinuousMotion.WIDTH, h = ContinuousMotion.HEIGHT;
                    first = new Mat(h, w, CvType.CV_8UC1); second = new Mat(h, w, CvType.CV_8UC1);
                    points = new MatOfPoint2f(); moved = new MatOfPoint2f(); back = new MatOfPoint2f();
                    forwardStatus = new MatOfByte(); backwardStatus = new MatOfByte();
                    forwardError = new MatOfFloat(); backwardError = new MatOfFloat();
                    available = true;
                }
            }
            if (!available) return null;
            int w = ContinuousMotion.WIDTH, h = ContinuousMotion.HEIGHT;
            List<Point> textured = new ArrayList<>(72);
            // Each point must have both horizontal and vertical texture. Avoid status/navigation bars.
            for (int y = 28; y < h - 25; y += 9) for (int x = 8; x < w - 7; x += 8) {
                int dx = 0, dy = 0;
                for (int v = -2; v <= 2; v++) for (int u = -2; u <= 2; u++) {
                    int i = (y+v)*w + x+u;
                    dx += Math.abs((from[i+1]&255) - (from[i-1]&255));
                    dy += Math.abs((from[i+w]&255) - (from[i-w]&255));
                }
                if (dx > 420 && dy > 420) textured.add(new Point(x,y));
            }
            if (textured.size() < 10) return null;
            Point[] input = textured.toArray(new Point[0]);
            first.put(0,0,from); second.put(0,0,to);
            points.fromArray(input);
            Size win = new Size(13,13);
            Video.calcOpticalFlowPyrLK(first,second,points,moved,forwardStatus,forwardError,win,2);
            Video.calcOpticalFlowPyrLK(second,first,moved,back,backwardStatus,backwardError,win,2);
            Point[] out = moved.toArray(), returned = back.toArray();
            byte[] ok = forwardStatus.toArray(), backOk = backwardStatus.toArray();
            float[] error = forwardError.toArray();
            double[] dy = new double[input.length];
            int[] band = new int[input.length];
            int n = 0;
            for (int i = 0; i < input.length; i++) if (ok[i] != 0 && backOk[i] != 0 && error[i] <= 18
                    && Math.hypot(input[i].x-returned[i].x, input[i].y-returned[i].y) <= 0.85
                    && out[i].y >= 8 && out[i].y <= h-8 && Math.abs(out[i].x-input[i].x) <= 1.15) {
                dy[n] = out[i].y-input[i].y;
                band[n++] = (input[i].x < w/2 ? 1 : 2) | (4 << Math.min(2, (int) input[i].y * 3 / h));
            }
            return FlowConsensus.vertical(dy, band, n);
        } catch (LinkageError | RuntimeException problem) {
            close();
            return null;
        }
    }

    @Override public void close() {
        for (Mat resource : new Mat[] {first,second,points,moved,back,
                forwardStatus,backwardStatus,forwardError,backwardError}) if (resource != null) resource.release();
        first = second = null;
        points = moved = back = null;
        forwardStatus = backwardStatus = null;
        forwardError = backwardError = null;
        available = false;
    }
}
