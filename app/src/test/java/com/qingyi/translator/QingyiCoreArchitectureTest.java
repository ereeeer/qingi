package com.qingyi.translator;

import android.text.InputType;
import com.qingyi.translator.capture.LanguageFilter;
import com.qingyi.translator.capture.PrivacyGuard;
import com.qingyi.translator.metrics.AcceptanceMetrics;
import com.qingyi.translator.model.BlockLifecycle;
import com.qingyi.translator.model.DocumentBlock;
import com.qingyi.translator.model.MountedBlock;
import com.qingyi.translator.model.VisualStyle;
import com.qingyi.translator.tracking.MonotonicScrollFusion;
import com.qingyi.translator.tracking.StencilVisualOdometer;
import java.util.Set;
import org.junit.Test;

import static org.junit.Assert.*;

public class QingyiCoreArchitectureTest {

    private static final long MS_TO_NANOS = 1_000_000L;

    @Test
    public void stationaryMicroNoiseProducesZeroPixelJitter() {
        MonotonicScrollFusion fusion = new MonotonicScrollFusion();
        fusion.reset(0L);

        float[] noise = {0.35f, -0.40f, 0.25f, -0.30f, 0.45f, -0.42f, 0.15f, -0.10f};
        for (int i = 0; i < noise.length; i++) {
            float y = fusion.onVisualStep((i + 1) * 8 * MS_TO_NANOS, noise[i]);
            assertEquals("Stationary noise must not jitter overlay", 0f, y, 0.001f);
        }
        assertTrue(fusion.isSettled(100 * MS_TO_NANOS));
    }

    @Test
    public void fastFlingAndAbruptStopHaveZeroOvershootAndZeroRebound() {
        MonotonicScrollFusion fusion = new MonotonicScrollFusion();
        fusion.reset(0L);

        float prevY = 0f;
        long t = 0L;
        // 模拟 120Hz 高速惯性上滑阅读（每帧 +36px）
        for (int i = 1; i <= 20; i++) {
            t = i * 8 * MS_TO_NANOS;
            float y = fusion.onVisualStep(t, 36f);
            assertTrue("Scroll must advance monotonically", y >= prevY);
            prevY = y;
        }
        assertEquals(720f, prevY, 0.5f);

        // 手指突然按住屏幕急停（连续 0 位移帧）：因为 Lead=0，绝不冲过 720px，也绝不往回抽！
        for (int i = 1; i <= 5; i++) {
            t += 8 * MS_TO_NANOS;
            float y = fusion.onVisualStep(t, 0f);
            assertEquals("Abrupt stop must have zero overshoot and zero rebound", 720f, y, 0.01f);
        }
        assertTrue(fusion.isSettled(t));
    }

    @Test
    public void delayedAndNoisyAccessibilitySentinelsNeverCauseBackwardRebound() {
        MonotonicScrollFusion fusion = new MonotonicScrollFusion();
        fusion.reset(0L);

        int sentinelDocTop = 1500;
        float prevY = 0f;
        long t = 0L;

        // 连续 30 帧单向滚动（每帧真实移动 +20px），期间注入滞后 24ms 且带 -14px 负向观测误差的哨兵读数
        for (int frame = 1; frame <= 30; frame++) {
            t = frame * 8 * MS_TO_NANOS;
            float yAfterVis = fusion.onVisualStep(t, 20f);
            assertTrue("Visual step must never move backward: frame=" + frame, yAfterVis >= prevY);
            prevY = yAfterVis;

            if (frame >= 5 && frame % 4 == 0) {
                // 3 帧前（24ms 前）真实 scrollY 应为 (frame - 3) * 20，故意叠加 -14px 偏小误差考验防回弹门控
                long rpcStart = (frame - 3) * 8 * MS_TO_NANOS - 2 * MS_TO_NANOS;
                long rpcEnd = (frame - 3) * 8 * MS_TO_NANOS + 2 * MS_TO_NANOS;
                int truePastScrollY = (frame - 3) * 20;
                int noisyImpliedScrollY = truePastScrollY - 14;
                int measuredScreenTop = sentinelDocTop - noisyImpliedScrollY;

                float yAfterSentinel = fusion.onSentinelMeasured(
                        sentinelDocTop, measuredScreenTop, rpcStart, rpcEnd, t);
                assertTrue("Delayed/noisy sentinel must NEVER yank overlay backward", yAfterSentinel >= prevY);
                prevY = yAfterSentinel;
            }
        }

        // 停止滚动后，无噪声精确哨兵在停稳态应把残差收敛到 <= 1px
        int finalTrueScrollY = Math.round(prevY) + 6;
        t += 12 * MS_TO_NANOS;
        fusion.onVisualStep(t, 0f);
        t += 12 * MS_TO_NANOS;
        fusion.onVisualStep(t, 0f);
        assertTrue(fusion.isSettled(t));

        fusion.onSentinelMeasured(sentinelDocTop, sentinelDocTop - finalTrueScrollY,
                t - 3 * MS_TO_NANOS, t - MS_TO_NANOS, t);
        assertEquals("Settled position must lock accurately to sentinel ground truth",
                finalTrueScrollY, fusion.currentScrollY(), 1.0f);
    }

    @Test
    public void intentionalReverseScrollFlipsDirectionCleanly() {
        MonotonicScrollFusion fusion = new MonotonicScrollFusion();
        fusion.reset(0L);

        long t = 8 * MS_TO_NANOS;
        fusion.onVisualStep(t, 25f);
        t += 8 * MS_TO_NANOS;
        float peak = fusion.onVisualStep(t, 25f);
        assertEquals(50f, peak, 0.1f);

        // 用户真实反向往下拉（每帧 -18px）
        t += 8 * MS_TO_NANOS;
        float afterReverse = fusion.onVisualStep(t, -18f);
        assertTrue("Confirmed reverse drag must move in reverse direction", afterReverse < peak);
        assertEquals(-1, fusion.activeDirection());
    }

    @Test
    public void stencilVisualOdometerIgnoresStaticOverlayMasksAndTracksTrueBackground() {
        StencilVisualOdometer odometer = new StencilVisualOdometer();
        int w = StencilVisualOdometer.RASTER_W;
        int h = StencilVisualOdometer.RASTER_H;
        int screenW = 1080;
        int screenH = 2400; // 1 raster row = 6.0 screen px

        byte[] basePage = new byte[w * h];
        // 构造非周期丰富纹理背景
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int val = 235;
                if (((y * 7 + x * 3) % 19 == 0) || ((y * 13 ^ x * 5) % 29 == 0)) {
                    val = 40 + ((y * 11 + x) % 70);
                }
                basePage[y * w + x] = (byte) val;
            }
        }

        // 真实底层页面向上滚动 6 个栅格行（对应屏幕 containerScrollDeltaY = +36 px）
        int trueShiftUpRows = 6;
        byte[] frame1 = new byte[w * h];
        byte[] frame2 = new byte[w * h];
        for (int y = 0; y < h; y++) {
            int src1 = Math.min(h - 1, y);
            int src2 = Math.min(h - 1, y + trueShiftUpRows);
            System.arraycopy(basePage, src1 * w, frame1, y * w, w);
            System.arraycopy(basePage, src2 * w, frame2, y * w, w);
        }

        // 在两帧正中央完全相同的位置叠加大面积【静止不动的模拟中文遮罩】（模拟全屏录屏拍到自身悬浮层）
        int maskScreenL = 120, maskScreenT = 540, maskScreenR = 820, maskScreenB = 1320;
        int mrL = maskScreenL * w / screenW;
        int mrT = maskScreenT * h / screenH;
        int mrR = maskScreenR * w / screenW;
        int mrB = maskScreenB * h / screenH;
        for (int y = mrT; y < mrB; y++) {
            for (int x = mrL; x < mrR; x++) {
                byte fakeChineseMaskPixel = (byte) (((x + y) % 5 == 0) ? 20 : 250);
                frame1[y * w + x] = fakeChineseMaskPixel;
                frame2[y * w + x] = fakeChineseMaskPixel; // 遮罩在屏幕中完全静止（dy=0）！
            }
        }

        int[] exclusionRects = {maskScreenL, maskScreenT, maskScreenR, maskScreenB};
        StencilVisualOdometer.OdometerReading reading = odometer.measure(
                frame1, frame2, screenW, screenH, 120, 2240, exclusionRects);

        assertTrue("Odometer must succeed despite 60%+ area covered by static overlay mask", reading.valid());
        assertFalse(reading.sceneCut());
        assertEquals("Must recover true +36px background scroll without being dragged to 0 by static mask",
                36f, reading.containerScrollDeltaYPx(), 3.0f);
    }

    @Test
    public void mountedBlockForbidsBlankMaskAndLifecycleForbidsBackwardFlicker() {
        DocumentBlock doc = new DocumentBlock(
                "1:1:99:10", 1, 1, 99, "Hello world", "Hello world",
                40, 300, 540, 360, 500, 80, 1, false, false, 100L
        );
        VisualStyle style = new VisualStyle(0xFFFFFFFF, 0xFFFFFFFF, false, 0xFF111111, 32f, 8f, true);

        try {
            new MountedBlock(doc, "   ", style, 32f, 200, 40, 1, false, 200L);
            fail("MountedBlock must reject empty translation to guarantee 0% blank masks");
        } catch (IllegalArgumentException expected) {
            // expected
        }

        assertTrue(BlockLifecycle.DISCOVERED.canTransitionTo(BlockLifecycle.MEASURED));
        assertTrue(BlockLifecycle.MEASURED.canTransitionTo(BlockLifecycle.MOUNTED));
        assertFalse("MOUNTED block must NEVER revert to DISCOVERED (prevents EN/ZH strobing)",
                BlockLifecycle.MOUNTED.canTransitionTo(BlockLifecycle.DISCOVERED));
    }

    @Test
    public void privacyGuardAndLanguageFilterEnforceRedLines() {
        assertTrue(PrivacyGuard.isSensitivePackage("com.bitwarden.mobile", Set.of()));
        assertTrue(PrivacyGuard.isSensitivePackage("com.eg.android.AlipayGphone", Set.of()));
        assertFalse(PrivacyGuard.isSensitivePackage("org.mozilla.firefox", Set.of()));

        assertTrue(PrivacyGuard.shouldEvadeNode(false, false,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
        assertTrue(PrivacyGuard.shouldEvadeNode(false, true, InputType.TYPE_CLASS_TEXT));
        assertTrue(PrivacyGuard.looksLikeRecoverySeedScreen(12, "1. apple 2. river 3. stone"));

        // 允许独立 :benchmark 进程试炼场，同时拦截主配置界面
        assertFalse(PrivacyGuard.isOwnUntranslatableWindow("com.qingyi.translator", "Qingyi Cross-Process Benchmark"));
        assertTrue(PrivacyGuard.isOwnUntranslatableWindow("com.qingyi.translator", "轻译"));

        assertTrue(LanguageFilter.shouldTranslate("Breaking news from global developers today"));
        assertTrue(LanguageFilter.shouldTranslate("こんにちは世界"));
        assertFalse(LanguageFilter.shouldTranslate("这是一段已经翻译好的原生中文内容"));
        assertFalse(LanguageFilter.shouldTranslate("https://developer.android.com/reference"));
        assertFalse(LanguageFilter.shouldTranslate("12:45"));
    }

    @Test
    public void acceptanceMetricsComputesFourCoreIndicatorsAccurately() {
        AcceptanceMetrics m = new AcceptanceMetrics();
        m.reset();
        m.recordScrollOffsetSample(4f, false);
        m.recordScrollOffsetSample(12f, false);
        m.recordScrollOffsetSample(0.8f, true);
        m.recordSettledCompleteness(10, 10);
        m.recordFrameRenderQuality(20, 0);
        m.recordTranslationDispatched();
        m.recordTranslationResult(true);

        assertEquals(0L, m.reboundCount());
        assertEquals(0.8f, m.latestSettleErrorPx(), 0.01f);
        assertEquals(100f, m.completenessRatePercent(), 0.01f);
        assertEquals(0f, m.occlusionCutRatePercent(), 0.01f);
        assertEquals(100f, m.translationSuccessRatePercent(), 0.01f);
    }
}
