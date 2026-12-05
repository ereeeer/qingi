package com.suix.reader;

final class TranslationLineWindow {
    record Range(int first, int end) {}

    static Range forScroll(int[] lineTops, int availableHeight, float progress, float lineStep) {
        int count = lineTops.length - 1;
        if (count < 1 || availableHeight < 1) return new Range(0, 0);
        int lastStart = 0;
        int suffix = lineTops[count] - availableHeight;
        while (lastStart < count - 1 && lineTops[lastStart] < suffix) lastStart++;
        int first = Math.min(lastStart, (int) (Math.max(0, progress) / Math.max(1f, lineStep)));
        int end = first;
        int bottom = lineTops[first] + availableHeight;
        while (end < count && lineTops[end + 1] <= bottom) end++;
        return new Range(first, end);
    }

    static int tallestLine(int[] lineTops) {
        int height = 0;
        for (int i = 1; i < lineTops.length; i++) height = Math.max(height, lineTops[i] - lineTops[i - 1]);
        return height;
    }

    private TranslationLineWindow() {}
}
