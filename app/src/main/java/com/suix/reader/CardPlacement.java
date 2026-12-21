package com.suix.reader;

/** Geometry for a native card which the other app actually exposed. No polling or input injection. */
final class CardPlacement {
    record Box(int left, int top, int right, int bottom) {
        int width() { return right - left; }
        int height() { return bottom - top; }
        boolean contains(Box row) {
            return row.width() > 0 && row.height() > 0 && left <= row.left && top <= row.top
                    && right >= row.right && bottom >= row.bottom;
        }
        Box offset(int dx, int dy) {
            return new Box(left + dx, top + dy, right + dx, bottom + dy);
        }
    }

    static boolean qualifies(String role, String id, Box card, Box viewport, int children,
                             boolean web, boolean scrollable) {
        if (web || scrollable || children < 1 || !viewport.contains(card)
                || card.top <= viewport.top + 2 || card.bottom >= viewport.bottom - 2
                || card.width() < 32 || card.height() < 24
                || card.height() * 5L >= viewport.height() * 4L) return false;
        return declared(role, id);
    }

    static boolean declared(String role, String id) {
        boolean type = role != null && (role.equals("CardView") || role.equals("MaterialCardView")
                || role.endsWith(".CardView") || role.endsWith(".MaterialCardView"));
        if (type) return true;
        if (id == null) return false;
        String name = id.substring(id.lastIndexOf('/') + 1);
        return name.equals("card") || name.equals("card_container")
                || name.endsWith("_card") || name.endsWith("_card_container");
    }

    static Box follow(Box card, Box original, Box now) {
        if (card == null || original.equals(now)) return card;
        return card.offset(now.left - original.left, now.top - original.top);
    }

    static int reserveRight(Box source, int right, Box other, int gap) {
        if (other.top >= source.bottom || other.bottom <= source.top || other.left < source.right)
            return right;
        return Math.min(right, Math.max(source.right, other.left - gap));
    }

    static int reserveBottom(int left, int right, Box source, int limit, Box other, int gap) {
        return reserveBottom(left, right, source.top, source.bottom, limit,
                other.left, other.top, other.right, other.bottom, gap);
    }

    static int reserveBottom(int left, int right, int sourceTop, int sourceBottom, int limit,
                             int otherLeft, int otherTop, int otherRight, int otherBottom, int gap) {
        if (otherBottom <= sourceTop || otherLeft >= right || otherRight <= left) return limit;
        if (otherTop < sourceBottom && otherBottom <= sourceBottom) return limit;
        return Math.min(limit, Math.max(sourceBottom, otherTop - gap));
    }

    static boolean fits(int inkTop, int inkEnd, int safeBottom) {
        return inkEnd > inkTop && inkEnd <= safeBottom;
    }
}
