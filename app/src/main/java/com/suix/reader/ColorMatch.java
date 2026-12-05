package com.suix.reader;

final class ColorMatch {
    static int distance(int first, int last) {
        return Math.max(Math.abs(((first >> 16) & 255) - ((last >> 16) & 255)),
                Math.max(Math.abs(((first >> 8) & 255) - ((last >> 8) & 255)),
                        Math.abs((first & 255) - (last & 255))));
    }
}
