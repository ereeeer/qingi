package com.suix.reader;

import org.junit.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.Assert.*;

public class ReadingAlgorithmsTest {
    @Test public void aMovingListCanReadDifferentParagraphsByOneIdOrSharedWord() {
        var first = ParagraphQuery.Signature.of("reader:id/body", "The library closes at six.");
        var second = ParagraphQuery.Signature.of("reader:id/body", "After the rain, the air smelled fresh.");
        var third = ParagraphQuery.Signature.of(null, "I opened the door.");
        assertEquals(new ParagraphQuery("reader:id/body", true), ParagraphQuery.forFirst(List.of(first, second, third)));
        assertEquals(new ParagraphQuery("the", false), ParagraphQuery.forFirst(List.of(third, first, second)));
        assertNull(ParagraphQuery.forFirst(List.of(first, ParagraphQuery.Signature.of(null, "Water falls."))));
    }

    @Test public void rowsEnteringMidGestureCanEstablishABaselineWithoutMixingTwoFrames() {
        var original = ScrollMath.Shift.ZERO;
        var atFirstRead = new ScrollMath.Shift(0, -374);
        var atSecondRead = new ScrollMath.Shift(0, -400);
        assertNull(ScrollMath.scanConsensus(List.of(atFirstRead, atSecondRead), 0));
        assertNull(ScrollMath.bindingOrigin(List.of(atFirstRead, atSecondRead), true, original));
        assertNull(ScrollMath.bindingOrigin(List.of(), true, original));
        assertEquals(original, ScrollMath.bindingOrigin(List.of(), false, original));
        var incoming = ScrollMath.Paragraph.bind(0, 91, ScrollMath.bindingOrigin(List.of(atFirstRead), true, original));
        var neighbor = ScrollMath.Paragraph.bind(0, 391, atFirstRead);
        var reverse = ScrollMath.scanConsensus(List.of(incoming.originAt(0, 178), neighbor.originAt(0, 478)), 0);
        assertEquals(178, incoming.screenTop(reverse));
        assertEquals(478, neighbor.screenTop(reverse));
    }
    @Test public void resizingTheSameWindowRetainsItsTranslationSession() {
        assertEquals(ReadingService.ForegroundChange.NONE,
                ReadingService.ForegroundChange.between(8, "reader", 8, "reader", true));
        assertEquals(ReadingService.ForegroundChange.RESIZED,
                ReadingService.ForegroundChange.between(8, "reader", 8, "reader", false));
        assertEquals(ReadingService.ForegroundChange.REPLACED,
                ReadingService.ForegroundChange.between(8, "reader", 9, "reader", true));
        assertEquals(ReadingService.ForegroundChange.REPLACED,
                ReadingService.ForegroundChange.between(8, "reader", 8, "other", false));
    }

    @Test public void viewportClippingRetainsParagraphLayoutThroughReverseScroll() {
        assertEquals(new CoverGeometry.Span(-40, 60), CoverGeometry.paragraphSpan(100, 0, 60, 0, 900));
        assertEquals(new CoverGeometry.Span(-14, 86), CoverGeometry.paragraphSpan(100, 0, 86, 0, 900));
        assertEquals(new CoverGeometry.Span(861, 961), CoverGeometry.paragraphSpan(100, 861, 900, 0, 900));
        assertEquals(new CoverGeometry.Span(300, 370), CoverGeometry.paragraphSpan(100, 300, 370, 0, 900));
        assertEquals(new CoverGeometry.Span(0, 900), CoverGeometry.paragraphSpan(2500, 0, 900, 0, 900));
        assertEquals(new CoverGeometry.Span(-1700, 800), CoverGeometry.paragraphSpan(2500, 0, 800, 0, 900));
        assertEquals(new CoverGeometry.Span(150, 2650), CoverGeometry.paragraphSpan(2500, 150, 900, 0, 900));
    }

    @Test public void cachedTraversalCannotMoveAnAlreadyRefreshedParagraphBackward() {
        assertFalse(CoverGeometry.acceptsTraversal(200, 180, true, true, true));
        assertFalse(CoverGeometry.acceptsTraversal(200, 210, true, true, true));
        assertTrue(CoverGeometry.acceptsTraversal(200, 210, false, true, true));
        assertFalse(CoverGeometry.acceptsTraversal(200, 210, true, false, true));
        assertFalse(CoverGeometry.acceptsTraversal(200, 199, true, true, false));
        assertFalse(CoverGeometry.acceptsTraversal(200, 210, false, true, false));
        assertTrue(CoverGeometry.acceptsTraversal(200, 210, false, false, false));
    }

    @Test public void aProjectedSiblingKeepsItsPositionThroughAReversalAndTheFirstIdleScan() {
        var sibling = new CoverGeometry.Placement(100);
        // The slow read started while scrolling forward and finished after the observed reversal.
        sibling.observed(240);
        assertFalse(sibling.accepts(210));
        // The cached tree is retrieved later, while the different screen position is still stale.
        assertFalse(sibling.acceptsScan(260, false, false));
        assertTrue(sibling.accepts(270));
        sibling.observed(270);
        assertTrue(sibling.acceptsScan(280, false, true));
        sibling.scanned(280);
        assertFalse(sibling.accepts(275));
    }

    @Test public void partialReadsAndNewParagraphKeepTheSameContainerCoordinatesAcrossReversal() {
        var first = ScrollMath.Paragraph.bind(20, 100, ScrollMath.Shift.ZERO);
        var second = ScrollMath.Paragraph.bind(20, 200, ScrollMath.Shift.ZERO);
        var third = ScrollMath.Paragraph.bind(20, 300, ScrollMath.Shift.ZERO);
        // First had already reported y=72 directly. That partial read must not shift its baseline.
        assertEquals(-28, first.originAt(20, 72).y(), 0);
        var forward = ScrollMath.scanConsensus(List.of(first.originAt(20, 60), second.originAt(20, 160)), 0);
        assertEquals(60, first.screenTop(forward));
        assertEquals(260, third.screenTop(forward));
        var entering = ScrollMath.Paragraph.bind(20, 355, forward);
        var reverse = ScrollMath.scanConsensus(List.of(second.originAt(20, 192), third.originAt(20, 292)), 0);
        assertEquals(92, first.screenTop(reverse));
        assertEquals(387, entering.screenTop(reverse));
        assertNull(ScrollMath.scanConsensus(List.of(first.originAt(20, 92), second.originAt(20, 160)), 0));
    }

    @Test public void predictionUsesSlowerWindowAndStopsExtrapolating() {
        ScrollMath math = new ScrollMath();
        math.add(new ScrollMath.Point(120, 0, -12));
        math.add(new ScrollMath.Point(160, 0, -20));
        math.add(new ScrollMath.Point(185, 0, -45));
        math.add(new ScrollMath.Point(200, 0, -60));
        assertEquals(-75, math.predict(201, 200, 25, 24).y(), 0.01f);
        assertEquals(-45, math.predict(201, 200, -25, 24).y(), 0.01f);
        assertEquals(-60, math.predict(240, 200, 50, 24).y(), 0.01f);
        assertEquals(0, ScrollMath.conservative(-1, 1), 0);
    }

    @Test public void repeatedTextIsComparedAtEveryPosition() {
        var first = new ScrollMath.Placement("重复", 10, 20, 40, 45);
        var second = new ScrollMath.Placement("重复", 10, 60, 40, 85);
        var moved = new ScrollMath.Placement("重复", 10, 70, 40, 95);
        assertEquals(ScrollMath.stableSignature(List.of(first, second)),
                ScrollMath.stableSignature(List.of(second, first)));
        assertNotEquals(ScrollMath.stableSignature(List.of(first, second)),
                ScrollMath.stableSignature(List.of(first, moved)));
    }

    @Test public void aParagraphCannotPaintOverAnAlreadyClaimedParagraph() {
        var claims = new CoverGeometry.Claims();
        claims.reset(4);
        assertTrue(claims.claim(20, 30, 300, 70));
        assertFalse(claims.claim(0, 0, 500, 500));
        assertFalse(claims.claim(40, 41, 290, 75));
        assertTrue(claims.claim(20, 70, 300, 110));
        assertFalse(claims.claim(80, 130, 80, 160));
        claims.reset(1);
        assertTrue(claims.claim(0, 0, 500, 500));
    }

    @Test public void onePixelSeamKeepsBothParagraphMasks() {
        var claims = new CoverGeometry.Claims();
        claims.reset(3);
        assertTrue(claims.claim(20, 30, 300, 70));
        assertTrue(claims.claim(20, 69, 300, 109));
        assertFalse(claims.claim(20, 69, 300, 109));
    }

    @Test public void pixelAnalysisDetectsTwoLinesAndRejectsBlank() {
        int paper = 0xfffafafa;
        int ink = 0xff122032;
        PixelInk.Shape shape = PixelInk.analyze((x, y) ->
                x >= 15 && x <= 80 && ((y >= 8 && y <= 17) || (y >= 27 && y <= 36))
                        && x % 7 >= 2 ? ink : paper, 96, 45, paper);
        assertTrue(shape.present());
        assertEquals(19, shape.pitch(), 1f);
        assertEquals(10, shape.glyphHeight(), 1f);
        assertEquals(ink, shape.ink());
        assertFalse(PixelInk.analyze((x, y) -> paper, 96, 45, paper).present());
    }

    @Test public void absoluteScrollMustMatchTwoDistinctPositionsBeforeItMovesTheGroup() {
        var axis = new ScrollMath.VerticalScroll();
        assertNull(axis.event(40, 10, 100));
        axis.observe(-20, 101, 11);
        assertNull(axis.event(60, 20, 200));
        axis.observe(-40, 201, 21);
        assertEquals(Integer.valueOf(-80), axis.event(100, 30, 300));
        assertNull(axis.event(70, 25, 310));
        assertEquals(Integer.valueOf(-30), axis.event(50, 40, 400));
        axis.observe(-80, 399, 39);
        assertEquals(Integer.valueOf(-20), axis.event(40, 50, 500));
        axis.observe(-90, 501, 51);
        assertNull(axis.event(20, 60, 600));
    }

    @Test public void microsoftReceivesOneBatchAndFallbackHandlesFailure() throws Exception {
        List<String> text = List.of("one", "two");
        var ok = OnlineTranslation.routed(text, batch -> {
            assertEquals(text, batch);
            return List.of("一", "二");
        }, source -> { throw new AssertionError("Fallback should not be called"); });
        assertEquals("二", ok.values().get("two"));
        var backup = OnlineTranslation.routed(text, batch -> { throw new IOException("unavailable"); },
                source -> source.equals("one") ? "一" : "二");
        assertEquals(ok.values(), backup.values());
        assertEquals(List.of("一", "二"), OnlineTranslation.parseMicrosoft(
                "[{\"translations\":[{\"text\":\"一\"}]},{\"translations\":[{\"text\":\"二\"}]}]", 2));
        assertTrue(OnlineTranslation.routed(text, null,
                source -> { throw new OnlineTranslation.HttpFailure(429); }).rateLimited());
    }
    @Test public void newlyVisibleParagraphDoesNotResetExistingOffset() {
        ScrollMath.Placement first = new ScrollMath.Placement("first", 10, 30, 150, 55);
        ScrollMath.Placement next = new ScrollMath.Placement("next", 10, 90, 150, 125);
        ScrollMath.Shift unchanged = ScrollMath.coordinateChange(List.of(first), List.of(first, next));
        assertEquals(0f, unchanged.y(), 0f);
        assertEquals(-32f, ScrollMath.remainingOffset(-32f, unchanged.y()), 0f);
        ScrollMath.Placement moved = new ScrollMath.Placement("first", 10, 10, 150, 35);
        ScrollMath.Shift applied = ScrollMath.coordinateChange(List.of(first), List.of(moved, next));
        assertEquals(-20f, applied.y(), 0f);
        assertEquals(-12f, ScrollMath.remainingOffset(-32f, applied.y()), 0f);
        assertEquals(0f, ScrollMath.remainingOffset(-32f, -33f), 0f);
    }

    @Test public void repeatedTextCanBeReconciledByStableNodeIdentity() {
        var first = new ScrollMath.Placement("repeat", 10, 70, 150, 95, 21);
        var second = new ScrollMath.Placement("repeat", 10, 190, 150, 215, 31);
        var stillFirst = new ScrollMath.Placement("repeat", 10, 51, 150, 76, 21);
        var stillSecond = new ScrollMath.Placement("repeat", 10, 171, 150, 196, 31);
        assertEquals(new ScrollMath.Shift(0, -19),
                ScrollMath.coordinateChange(List.of(first, second), List.of(stillFirst, stillSecond)));
        var recycled = new ScrollMath.Placement("repeat", 10, 51, 150, 76, 42);
        assertTrue(ScrollMath.samePositions(List.of(stillFirst, stillSecond), List.of(recycled, stillSecond)));
    }

    @Test public void reconciliationKeepsOnlyMotionNewerThanScan() {
        ScrollMath motion = new ScrollMath();
        motion.add(new ScrollMath.Point(100, 0, 0));
        motion.add(new ScrollMath.Point(110, 0, 20));
        motion.add(new ScrollMath.Point(130, 5, 65));
        assertEquals(new ScrollMath.Shift(5, 45), motion.offsetAfter(115));
        assertEquals(ScrollMath.Shift.ZERO, motion.offsetAfter(130));
        motion.rebase(0, 20);
        assertEquals(new ScrollMath.Shift(5, 45), motion.offsetAfter(115));
    }

    @Test public void anchorsDoNotJumpBackOnAnUnconfirmedZeroReading() {
        assertFalse(ScrollMath.acceptAnchor(1, 1, 80, 240, 30, true, true));
        assertFalse(ScrollMath.acceptAnchor(2, 2, 30, 240, 30, true, true));
        assertTrue(ScrollMath.acceptAnchor(2, 2, 80, 240, 30, true, true));
        assertFalse(ScrollMath.acceptAnchor(1, 0, 80, 240, 30, false, true));
        assertTrue(ScrollMath.acceptAnchor(2, 0, 80, 240, 30, false, true));
        assertTrue(ScrollMath.acceptAnchor(1, 0, 40, 16, 30, false, true));
    }

    @Test public void scrollUsesMeasuredDeltaUntilAnAnchorSupportsPrediction() {
        ScrollMath math = new ScrollMath();
        math.add(new ScrollMath.Point(100, 0, 0));
        math.add(new ScrollMath.Point(120, 0, -20));
        math.add(new ScrollMath.Point(140, 0, -40));
        assertEquals(new ScrollMath.Shift(0, -40), math.displayOffset(150, 140, -50, 24, 0, 0, -40));
        assertEquals(new ScrollMath.Shift(0, -40), math.displayOffset(190, 180, -50, 24, 140, 0, -40));
        assertEquals(ScrollMath.Shift.ZERO, math.displayOffset(150, 140, 50, 24, 0, 0, 0));
        assertNotEquals(new ScrollMath.Shift(0, -40), math.displayOffset(150, 140, -50, 24, 145, 0, -40));
        assertFalse(ScrollMath.moving(140, 290));
        assertTrue(ScrollMath.moving(140, 289));
    }

    @Test public void movingScanRequiresAgreementBetweenMultipleMatchingNodes() {
        var a = new ScrollMath.Shift(0, -600);
        var b = new ScrollMath.Shift(2, -596);
        var unrelated = new ScrollMath.Shift(0, 270);
        assertNull(ScrollMath.scanConsensus(List.of(a), 12));
        assertNull(ScrollMath.scanConsensus(List.of(a, unrelated), 12));
        assertEquals(new ScrollMath.Shift(1, -598), ScrollMath.scanConsensus(List.of(a, unrelated, b), 12));
    }

    @Test public void shortTranslationKeepsAShortSentenceOrUsesAnExcerpt() {
        assertEquals("已完成", TranslationExcerpt.from("已完成"));
        String concise = TranslationExcerpt.from("这是一个有足够长度的短句。这里还有接下来必须在详细翻译中保留的其他信息。");
        assertTrue(concise.startsWith("这是一个"));
        assertFalse(concise.contains("…"));
        String repeatedEmoji = "🙂".repeat(40);
        String emojiExcerpt = TranslationExcerpt.from(repeatedEmoji);
        assertFalse(emojiExcerpt.contains("…"));
        assertTrue(emojiExcerpt.codePointCount(0, emojiExcerpt.length()) <= 40);
    }

    private static float eventY(ScrollDisplacement track, int dy, int absolute, long time) {
        track.move(track.read(0, dy, 0, absolute, 500, 800, time), time);
        return track.offset().y();
    }

    @Test public void delayedAbsoluteReportsCannotReverseRealForwardSteps() {
        var track = new ScrollDisplacement();
        assertEquals(0, eventY(track, 0, 100, 100), 0);
        assertEquals(-20, eventY(track, 20, 100, 120), 0);
        assertEquals(-40, eventY(track, 20, 140, 140), 0);
        assertEquals(-60, eventY(track, 20, 120, 160), 0);
        assertEquals(-60, eventY(track, 0, 160, 168), 0);
        assertEquals(-60, track.at(180).y(), 0);
        assertEquals(-40, eventY(track, -20, 160, 185), 0);
    }

    @Test public void settledCoordinatesAreAdoptedOnceAndLateEventsDoNotMoveThemAgain() {
        var track = new ScrollDisplacement();
        eventY(track, 0, 100, 100);
        eventY(track, 80, 180, 110);
        track.rebase(300);
        assertEquals(0, eventY(track, 40, 220, 240), 0);
        assertEquals(-8, eventY(track, 8, 228, 310), 0);
        assertEquals(-8, eventY(track, 40, 220, 240), 0);
        assertEquals(-8, track.at(1000).y(), 0);
    }

    @Test public void absoluteOnlySourcesCanStopReverseAndResumeAfterRelayout() {
        var track = new ScrollDisplacement();
        assertEquals(0, eventY(track, -1, 100, 100), 0);
        assertEquals(-30, eventY(track, -1, 130, 110), 0);
        assertEquals(-29, eventY(track, -1, 129, 118), 0);
        assertEquals(-29, eventY(track, 0, 129, 140), 0);
        track.rebase(500);
        assertEquals(9, eventY(track, 0, 120, 600), 0);
    }

    @Test public void lateAbsoluteAcknowledgementAfterIdleIsNotAnotherGestureStep() {
        var track = new ScrollDisplacement();
        eventY(track, 12, 100, 100);
        assertEquals(-12, eventY(track, 0, 112, 350), 0);
        assertEquals(-16, eventY(track, 0, 116, 360), 0);
    }

    @Test public void switchingFromRelativeToUnavailableStartsANewAbsoluteBaseline() {
        var track = new ScrollDisplacement();
        eventY(track, 12, 0, 100);
        assertEquals(-12, eventY(track, -1, 55, 110), 0);
        assertEquals(-22, eventY(track, -1, 65, 120), 0);
        assertEquals(-12, track.at(110).y(), 0);
    }

    @Test public void scrollReadCanBeProjectedForwardOrBackwardUsingLaterEvents() {
        ScrollMath events = new ScrollMath();
        events.add(new ScrollMath.Point(0, 0, 0));
        events.add(new ScrollMath.Point(80, 0, -20));
        events.add(new ScrollMath.Point(110, 4, -60));
        events.add(new ScrollMath.Point(240, 7, -90));
        assertEquals(new ScrollMath.Shift(7, -70), events.offsetAfter(100));
        assertEquals(new ScrollMath.Shift(4, -40), events.offsetBetween(100, 120));
        assertEquals(new ScrollMath.Shift(-4, 40), events.offsetBetween(120, 100));
    }

    @Test public void lateEventsCatchTheNodesWithoutApplyingTheSame72PixelsTwice() {
        var track = new ScrollDisplacement();
        var gate = new ScrollMath.SnapshotGate();
        track.move(new ScrollMath.Shift(0, 347), 100);
        assertFalse(gate.observe(new ScrollMath.Shift(0, 419 - track.at(100).y()), 24, 0, 100));
        assertEquals(347, track.offset().y(), 0);
        track.move(new ScrollMath.Shift(0, 471), 200);
        assertFalse(gate.observe(new ScrollMath.Shift(0, 818 - track.at(200).y()), 24, 0, 200));
        assertEquals(818, track.offset().y(), 0);
        track.rebase(350);
        track.move(new ScrollMath.Shift(0, 72), 349);
        assertEquals(ScrollMath.Shift.ZERO, track.offset());
    }

    @Test public void twoFreshDisagreementsSwitchTheContainerToSnapshotsUntilSettled() {
        var gate = new ScrollMath.SnapshotGate();
        assertFalse(gate.observe(new ScrollMath.Shift(0, -955), 26, 41, 100));
        assertFalse(gate.observe(new ScrollMath.Shift(0, -950), 26, 43, 140));
        assertTrue(gate.observe(new ScrollMath.Shift(0, -950), 26, 43, 220));
        assertTrue(gate.observe(ScrollMath.Shift.ZERO, 26, 43, 250));
        assertFalse(new ScrollMath.SnapshotGate().snapshot());
    }

    @Test public void remoteWaitAllowsTheRecordedSlowReplyAndLongerParagraphs() {
        assertTrue(OnlineTranslation.remoteWaitMillis(1) > 3_212);
        assertTrue(OnlineTranslation.remoteWaitMillis(6) > OnlineTranslation.remoteWaitMillis(1));
        assertEquals(25_000, OnlineTranslation.remoteWaitMillis(100));
    }

    @Test public void lateAncestorEventKeepsPerNodeReadTimesInOrder() {
        var track = new ScrollDisplacement();
        track.move(new ScrollMath.Shift(0, -20), 100);
        track.move(new ScrollMath.Shift(0, -40), 120);
        track.move(new ScrollMath.Shift(0, -100), 110);
        assertEquals(-20, track.at(105).y(), 0);
        assertEquals(-120, track.at(115).y(), 0);
        assertEquals(-160, track.offset().y(), 0);
    }

    @Test public void explicitFlingDeltaCanExceedTheContainerViewport() {
        var track = new ScrollDisplacement();
        assertEquals(-1245, eventY(track, 1245, -1, 100), 0);
    }

    @Test public void onlineDeadlineLeavesOriginalRequestAvailableWhenLocalModelIsMissing() throws Exception {
        var slow = new java.util.concurrent.FutureTask<>(() -> "译文");
        try {
            OnlineTranslation.awaitProvider(slow, 5);
            fail("Slow provider should release the route at the deadline");
        } catch (java.util.concurrent.TimeoutException expected) {
            assertFalse(slow.isCancelled());
        }
        slow.run();
        assertEquals("译文", OnlineTranslation.awaitProvider(slow, 5));

        var throttled = new java.util.concurrent.FutureTask<String>(() -> {
            throw new OnlineTranslation.HttpFailure(429);
        });
        throttled.run();
        try {
            OnlineTranslation.awaitProvider(throttled, 5);
            fail("The routing layer must see the original status");
        } catch (OnlineTranslation.HttpFailure expected) {
            assertEquals(429, expected.status);
        }
    }

    @Test public void fallbackSplitsUtf8AndRejectsQuotaMessages() throws Exception {
        String text = "乌鸦用石子把水升高。".repeat(24);
        List<String> pieces = OnlineTranslation.splitUtf8(text, 120);
        assertTrue(pieces.size() > 1);
        assertEquals(text, String.join("", pieces));
        for (String piece : pieces) {
            assertTrue(piece.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 120);
        }
        assertEquals("A & B", OnlineTranslation.parseBackup(
                "{\"responseStatus\":200,\"responseData\":{\"translatedText\":\"A &amp; B\"}}"));
        try {
            OnlineTranslation.parseBackup("{\"responseStatus\":429}");
            fail("Quota responses must not be drawn as translations");
        } catch (OnlineTranslation.HttpFailure failure) {
            assertEquals(429, failure.status);
        }
    }
    @Test public void longTranslationsUseActualLineHeightsAndRevealOverflow() {
        int[] lines = {0, 18, 36, 56, 84, 102, 120, 142, 162, 182, 204};
        assertEquals(new TranslationLineWindow.Range(0, 7), TranslationLineWindow.forScroll(lines, 145, 0, 20));
        assertEquals(new TranslationLineWindow.Range(0, 4), TranslationLineWindow.forScroll(lines, 93, 0, 20));
        assertEquals(new TranslationLineWindow.Range(2, 9), TranslationLineWindow.forScroll(lines, 150, 42, 20));
        assertEquals(new TranslationLineWindow.Range(5, 10), TranslationLineWindow.forScroll(lines, 105, 130, 20));
        assertEquals(new TranslationLineWindow.Range(0, 10), TranslationLineWindow.forScroll(lines, 210, 130, 20));
        assertEquals(new TranslationLineWindow.Range(0, 0), TranslationLineWindow.forScroll(lines, 10, 0, 20));
    }
    @Test public void partialGlyphCoordinatesCannotReplaceTheFullSourceBox() {
        assertTrue(CoverGeometry.completeGlyphCoverage("A B", 3, index -> index != 1));
        assertFalse(CoverGeometry.completeGlyphCoverage("A B", 2, index -> true));
        assertFalse(CoverGeometry.completeGlyphCoverage("A B", 3, index -> index != 2));
        assertFalse(CoverGeometry.completeGlyphCoverage("  ", 2, index -> true));
    }

    @Test public void redrawsBetweenEventsWithoutDriftAfterScrollingStops() {
        ScrollMath math = new ScrollMath();
        math.add(new ScrollMath.Point(100, 0, 0));
        math.add(new ScrollMath.Point(120, 0, -20));
        math.add(new ScrollMath.Point(140, 0, -40));
        assertEquals(-40f, math.predictDisplay(140, 140, 0, 24).y(), 0.01f);
        assertEquals(-50f, math.predictDisplay(150, 140, 0, 24).y(), 0.01f);
        assertEquals(-56f, math.predictDisplay(156, 140, 0, 24).y(), 0.01f);
        assertEquals(-40f, math.predictDisplay(181, 140, 0, 24).y(), 0.01f);
    }

    @org.junit.Test public void overflowEndsAtTheNextParagraphInTheSameColumn() {
        org.junit.Assert.assertEquals(150, CoverGeometry.overflowBottom(0, 80, 100, 5, 70, 150, 180, 400));
        org.junit.Assert.assertEquals(100, CoverGeometry.overflowBottom(0, 80, 100, 5, 70, 98, 140, 400));
        org.junit.Assert.assertEquals(400, CoverGeometry.overflowBottom(0, 80, 100, 81, 180, 150, 180, 400));
        org.junit.Assert.assertEquals(400, CoverGeometry.overflowBottom(0, 80, 100, 0, 80, 90, 100, 400));
        org.junit.Assert.assertEquals(120, CoverGeometry.overflowBottom(0, 80, 100, 5, 70, 150, 180, 120));
    }

    @org.junit.Test public void readingAndPreviewUseTheSelectedFontSize() {
        org.junit.Assert.assertEquals(14f, SettingsStore.bodyTextSp(100), 0.001f);
        org.junit.Assert.assertEquals(9.8f, SettingsStore.bodyTextSp(70), 0.001f);
        org.junit.Assert.assertEquals(18.2f, SettingsStore.bodyTextSp(130), 0.001f);
    }

    @Test public void fontUpgradeLiftsOnlyTheOldDefaultAndAllowsChoosingItAgain() {
        assertEquals(125, SettingsStore.effectiveFontScale(0, 100));
        assertEquals(110, SettingsStore.effectiveFontScale(0, 110));
        assertEquals(85, SettingsStore.effectiveFontScale(0, 85));
        assertEquals(100, SettingsStore.effectiveFontScale(100, 100));
        assertEquals(150, SettingsStore.effectiveFontScale(170, 100));
        assertEquals(17.5f, SettingsStore.bodyTextSp(SettingsStore.DEFAULT_FONT_SCALE), 0.001f);
    }

    @Test public void largeFontStaysLargerThanTheOldDefaultEvenInCompactLayouts() {
        float large = SettingsStore.bodyTextSp(SettingsStore.DEFAULT_FONT_SCALE);
        assertEquals(15.75f, ReadingFrame.compactTextSize(large, 1f, 125, false), 0.001f);
        assertEquals(14.7f, ReadingFrame.compactTextSize(large, 1f, 125, true), 0.001f);
        assertEquals(10.08f, ReadingFrame.compactTextSize(14f, 1f, 100, true), 0.001f);
    }

    @Test public void adjacentToolbarButtonsProtectTheWholeRowButSeparateRowsDoNot() {
        assertEquals(104, CoverGeometry.toolbarBottom(65, 104, 70, 102));
        assertEquals(Integer.MIN_VALUE, CoverGeometry.toolbarBottom(65, 104, 102, 130));
    }

    @Test public void recordingParagraphUsesItsRemainingHeightAcrossRows() {
        assertEquals(10, CoverGeometry.rowSpacing(165, 125, 5, 19));
        assertEquals(0, CoverGeometry.rowSpacing(165, 220, 7, 19));
        assertEquals(0, CoverGeometry.rowSpacing(165, 25, 1, 19));
        assertEquals(12, CoverGeometry.rowSpacing(480, 125, 5, 19));
    }

    @Test public void scanningAStationaryViewportCannotMoveALongParagraphBackToTheTopEdge() {
        assertEquals(new CoverGeometry.Span(-470, 950), CoverGeometry.verticalPlacement(-470, 950, 80, 810, 80, 810));
        assertEquals(new CoverGeometry.Span(-435, 985), CoverGeometry.verticalPlacement(-435, 985, 80, 810, 80, 810));
        assertEquals(new CoverGeometry.Span(-710, 710), CoverGeometry.verticalPlacement(-470, 950, 80, 710, 80, 810));
        assertEquals(new CoverGeometry.Span(120, 210), CoverGeometry.verticalPlacement(110, 200, 120, 210, 80, 810));
    }
}
