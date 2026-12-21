package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

/** Confirmed 2.73 fit rules: stay inside original area; concise without ellipsis; cover when unready. */
public class FitInsideOriginalTest {

    @Test public void conciseReplacementHasNoEllipsisAndIsNotACutOffHalfSentence() {
        String full = "这是一个有足够长度的短句。这里还有接下来必须在详细翻译中保留的其他信息。";
        String concise = TranslationExcerpt.from(full);
        assertFalse(concise.contains("…"));
        assertFalse(concise.contains("..."));
        assertTrue(TranslationExcerpt.isCompleteConcise(full, concise));
        assertTrue(concise.endsWith("。") || concise.contains("。"));
        assertFalse(concise.equals(full));

        String english = "Interest rates will stay higher for longer. Markets priced in a sharp cut next quarter.";
        String shortEn = TranslationExcerpt.from(english);
        assertFalse(shortEn.contains("…"));
        assertFalse(shortEn.contains("..."));
        assertTrue(TranslationExcerpt.isCompleteConcise(english, shortEn));
        assertTrue(shortEn.trim().endsWith(".") || shortEn.contains("."));

        String emoji = "🙂".repeat(40);
        String shortEmoji = TranslationExcerpt.from(emoji);
        assertFalse(shortEmoji.contains("…"));
        assertFalse(shortEmoji.contains("..."));
        assertTrue(TranslationExcerpt.isCompleteConcise(emoji, shortEmoji));
    }

    @Test public void translationLayoutStaysInsideTheOriginalBounds() {
        assertTrue(ReadingOverlay.translationInsideOriginal(100, 180, 100, 200));
        assertTrue(ReadingOverlay.translationInsideOriginal(100, 200, 100, 200));
        assertFalse(ReadingOverlay.translationInsideOriginal(100, 220, 100, 200));
        assertFalse(ReadingOverlay.translationInsideOriginal(90, 180, 100, 200));

        // Soft clip must not spill past the planned original bottom.
        assertEquals(100, ReadingOverlay.softExpandedBottom(100, 400, 160));
        assertEquals(100, ReadingOverlay.softExpandedBottom(100, 200, 220));
        assertEquals(90, ReadingOverlay.softExpandedBottom(100, 90, 160));
        assertEquals(100, ReadingOverlay.effectiveTranslationClipBottom(100, 90));
        assertEquals(100, ReadingOverlay.effectiveTranslationClipBottom(100, 100));

        // When full/compact/tiny overflow, prefer the prepared concise variant.
        assertEquals(3, ReadingFrame.layoutVariant(50, 360, 290, 270, 70));
        assertEquals(3, ReadingFrame.layoutVariant(80, 360, 290, 270, 70));
        assertEquals(0, ReadingFrame.layoutVariant(200, 360, 0, 0, 0));
    }

    @Test public void unreadyTranslationCoversTheOriginalInsteadOfLeavingItPartlyVisible() {
        assertTrue(ReadingOverlay.coversUnreadyOriginal(true, false, false));
        assertTrue(ReadingOverlay.coversUnreadyOriginal(false, true, false));
        assertTrue(ReadingOverlay.coversUnreadyOriginal(false, false, true));
        assertFalse(ReadingOverlay.coversUnreadyOriginal(false, false, false));
    }

    @Test public void thousandsCommaIsNotAClauseBreak() {
        String s = "Up to 50,000 yuan of bonus points can be redeemed for gifts";
        String concise = TranslationExcerpt.from(s);
        assertEquals(s, concise);
        assertFalse(concise.equals("Up to 50,"));
        assertFalse(TranslationExcerpt.isCompleteConcise(s, "Up to 50,"));
        assertFalse(TranslationExcerpt.isCompleteConcise(s, "Up to 50"));
    }

    @Test public void enumerationCommaIsNotAClauseBreakAndNeverEndsTheRendering() {
        String s = "支持跨行转账、信用卡还款、生活缴费以及更多金融服务功能说明";
        String concise = TranslationExcerpt.from(s);
        assertEquals(s, concise);
        assertFalse(concise.endsWith("、"));
        assertFalse(TranslationExcerpt.isCompleteConcise(s, "支持跨行转账、信用卡还款、"));
        assertFalse(TranslationExcerpt.isCompleteConcise("甲，乙，丙丁戊己庚辛", "甲，"));
    }

    @Test public void hyphenatedWordsAreNeverSplit() {
        String s = "year-end bonus management list for employees and their families during the holiday season";
        String concise = TranslationExcerpt.from(s);
        assertEquals(s, concise);
        assertFalse(TranslationExcerpt.isCompleteConcise(s, "year-"));
        assertFalse(TranslationExcerpt.isCompleteConcise(s, "year"));
        String clause = "Check the year-end statement, then confirm the balance before the deadline arrives";
        String shortClause = TranslationExcerpt.from(clause);
        assertEquals("Check the year-end statement", shortClause);
        assertFalse(shortClause.endsWith(","));
    }

    @Test public void textWithoutACompleteBoundaryKeepsTheFullWording() {
        String s = "账户总览与本月收支情况以及更多详细说明文字内容继续往后延伸没有句号";
        assertEquals(s, TranslationExcerpt.from(s));
        assertTrue(TranslationExcerpt.candidates(s).isEmpty());
    }

    @Test public void completeSentenceIsPreferredAndClausesDropTheirComma() {
        assertEquals("这是一个有足够长度的短句。",
                TranslationExcerpt.from("这是一个有足够长度的短句。这里还有接下来必须在详细翻译中保留的其他信息。"));
        java.util.List<String> clauses = TranslationExcerpt.candidates("如果账户余额不足，系统会自动提示用户充值，并且暂停后续的自动扣款操作");
        assertFalse(clauses.isEmpty());
        for (String c : clauses) {
            assertFalse(c.endsWith("，"));
            assertFalse(c.contains("…"));
        }
    }

    @Test public void maskBottomKeepsTheCoverPaddingBelowTheNodeBox() {
        // Node bottom 400; cover already extends to 403; padToBounds adds 2dp*density padding -> 406.
        int boxBottom = 400, coverBottom = 403, pad = 3;
        int padded = Math.max(coverBottom, boxBottom) + pad;
        int maskBottom = ReadingOverlay.maskBottomKeepingCover(padded, coverBottom);
        assertEquals(406, maskBottom);
        assertTrue(maskBottom > boxBottom);
        // Never below the original cover even if padding math were smaller.
        assertEquals(403, ReadingOverlay.maskBottomKeepingCover(401, coverBottom));
    }

    @Test public void danglingConditionClauseIsNotUsedAsConciseRendering() {
        String s = "如果余额不足，请先充值后再继续支付本次订单";
        assertNotEquals("如果余额不足", TranslationExcerpt.from(s));
        assertEquals(s, TranslationExcerpt.from(s));
        assertFalse(TranslationExcerpt.candidates(s).contains("如果余额不足"));
        assertEquals("If the balance is insufficient, please top up before paying for this order",
                TranslationExcerpt.from("If the balance is insufficient, please top up before paying for this order"));
        // A later complete sentence is preferred over a dangling condition.
        String two = "虽然活动已经结束。您仍可在订单页查看历史记录。还有其他说明文字在后面继续展开。";
        for (String c : TranslationExcerpt.candidates(two)) assertFalse(c.equals("虽然活动已经结束。"));
        // A condition answered inside the same sentence stays a complete sentence.
        assertEquals("如果余额不足，请先充值。", TranslationExcerpt.from("如果余额不足，请先充值。之后再继续支付本次订单。"));
    }

    @Test public void visibleWholeLinesMustFormACompleteSentenceOrClearClause() {
        String full = "账户余额不足，请先充值。然后再继续支付本次订单";
        assertTrue(TranslationExcerpt.visibleLinesAreComplete(full, full));
        assertTrue(TranslationExcerpt.visibleLinesAreComplete(full, "账户余额不足，请先充值。"));
        assertFalse(TranslationExcerpt.visibleLinesAreComplete(full, "账户余额不足，请先"));
        assertFalse(TranslationExcerpt.visibleLinesAreComplete("如果余额不足，请先充值后再继续支付本次订单", "如果余额不足"));
        assertTrue(TranslationExcerpt.visibleLinesAreComplete("如果余额不足，请先充值后再继续支付本次订单", "如果余额不足，请先充值后再继续支付本次订单"));
    }
    @Test public void widerColumnDoesNotLetTranslationGlyphsExtendPastOriginalLeftOrRight() {
        int boxLeft = 100, boxRight = 400;
        // Neighbors support a wider column to the right.
        int[] wide = ReadingOverlay.translationSpan(100, 560, boxLeft, boxRight);
        assertEquals(boxLeft, wide[0]);
        assertEquals(boxRight, wide[1]);
        // Column widened on the left as well.
        int[] both = ReadingOverlay.translationSpan(60, 520, boxLeft, boxRight);
        assertEquals(boxLeft, both[0]);
        assertEquals(boxRight, both[1]);
        // A neighbor constrained the column inside the box: keep the narrower column.
        int[] narrow = ReadingOverlay.translationSpan(100, 330, boxLeft, boxRight);
        assertEquals(100, narrow[0]);
        assertEquals(330, narrow[1]);
        int[] inset = ReadingOverlay.translationSpan(120, 380, boxLeft, boxRight);
        assertEquals(120, inset[0]);
        assertEquals(380, inset[1]);
        // Glyph placement: left edge plus padding stays inside the span, and the layout
        // width never exceeds the span.
        int padding = 2;
        int layoutWidth = Math.max(1, (wide[1] - wide[0]) - padding * 2);
        assertTrue(wide[0] + padding >= boxLeft);
        assertTrue(wide[0] + padding + layoutWidth <= boxRight);
    }
}
