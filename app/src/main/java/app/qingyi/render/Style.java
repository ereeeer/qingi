package app.qingyi.render;

import app.qingyi.tracking.Box;

/** Text ink extent relative to the uncut node. */
public record Style(Box ink, int paper, int color, float textPx, boolean centered) {}
