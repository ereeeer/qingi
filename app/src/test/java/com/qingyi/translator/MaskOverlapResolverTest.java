package com.qingyi.translator;

import com.qingyi.translator.render.MaskOverlapResolver;
import com.qingyi.translator.render.MaskOverlapResolver.MaskRect;
import com.qingyi.translator.render.MaskOverlapResolver.Placement;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.*;

public class MaskOverlapResolverTest {

    private static Placement byId(List<Placement> out, String id) {
        for (Placement p : out) {
            if (p.id().equals(id)) return p;
        }
        throw new AssertionError("missing placement: " + id);
    }

    private static boolean overlap(Placement a, Placement b, int gap) {
        return a.left() < b.right() + gap && b.left() < a.right() + gap
                && a.top() < b.bottom() + gap && b.top() < a.bottom() + gap;
    }

    @Test
    public void nonOverlappingMasksStayUnchanged() {
        List<MaskRect> in = List.of(
                new MaskRect("a", 0, 0, 300, 100, 1),
                new MaskRect("b", 0, 200, 300, 300, 2));
        List<Placement> out = MaskOverlapResolver.resolve(in, 0, 0, 1080, 2400, 8);
        for (Placement p : out) {
            assertFalse(p.moved());
            assertFalse(p.unresolved());
        }
        assertEquals(0, byId(out, "a").top());
        assertEquals(200, byId(out, "b").top());
    }

    @Test
    public void laterMaskYieldsDownwardByMinimalShift() {
        List<MaskRect> in = List.of(
                new MaskRect("a", 0, 0, 300, 100, 1),
                new MaskRect("b", 0, 60, 300, 160, 2));
        List<Placement> out = MaskOverlapResolver.resolve(in, 0, 0, 1080, 2400, 8);
        Placement a = byId(out, "a");
        Placement b = byId(out, "b");
        assertEquals(108, b.top());
        assertTrue(b.moved());
        assertFalse(b.unresolved());
        assertFalse(overlap(a, b, 8));
        assertEquals(100, a.bottom());
        assertEquals(8, b.top() - a.bottom());
    }

    @Test
    public void downwardBlockedYieldsUpward() {
        // 容器底边 200：b 向下会越界（168+60>200），只能向上退让到 32
        List<MaskRect> in = List.of(
                new MaskRect("a", 0, 100, 300, 160, 1),
                new MaskRect("b", 0, 140, 300, 200, 2));
        List<Placement> out = MaskOverlapResolver.resolve(in, 0, 0, 1080, 200, 8);
        Placement a = byId(out, "a");
        Placement b = byId(out, "b");
        assertEquals(32, b.top());
        assertTrue(b.moved());
        assertFalse(b.unresolved());
        assertFalse(overlap(a, b, 8));
        assertEquals(8, a.top() - b.bottom());
    }

    @Test
    public void bothDirectionsBlockedKeepsOriginalAndMarksUnresolved() {
        // 向下越界、向上越过顶边：必须保持原位并如实标记，绝不缩放/裁切
        List<MaskRect> in = List.of(
                new MaskRect("a", 0, 0, 300, 100, 1),
                new MaskRect("b", 0, 60, 300, 120, 2));
        List<Placement> out = MaskOverlapResolver.resolve(in, 0, 0, 1080, 120, 8);
        Placement b = byId(out, "b");
        assertTrue(b.unresolved());
        assertFalse(b.moved());
        assertEquals(60, b.top());
        assertEquals(120, b.bottom());
    }

    @Test
    public void priorityBeatsInputOrderAndOutputFollowsInputOrder() {
        // low 在输入中排前，但 high 优先级更高：high 原位占住，low 退让
        List<MaskRect> in = List.of(
                new MaskRect("low", 0, 60, 300, 160, 5),
                new MaskRect("high", 0, 0, 300, 100, 1));
        List<Placement> out = MaskOverlapResolver.resolve(in, 0, 0, 1080, 2400, 8);
        assertEquals("输出必须与输入同序", "low", out.get(0).id());
        assertEquals("high", out.get(1).id());
        assertEquals(0, byId(out, "high").top());
        assertEquals(108, byId(out, "low").top());
        assertFalse(overlap(byId(out, "low"), byId(out, "high"), 8));
    }

    @Test
    public void minGapRespectedAcrossChain() {
        List<MaskRect> in = List.of(
                new MaskRect("a", 0, 0, 300, 40, 1),
                new MaskRect("b", 0, 30, 300, 70, 2),
                new MaskRect("c", 0, 60, 300, 100, 3));
        List<Placement> out = MaskOverlapResolver.resolve(in, 0, 0, 1080, 2400, 4);
        Placement a = byId(out, "a");
        Placement b = byId(out, "b");
        Placement c = byId(out, "c");
        assertEquals(44, b.top());
        assertEquals(88, c.top());
        assertEquals(4, b.top() - a.bottom());
        assertEquals(4, c.top() - b.bottom());
        assertFalse(overlap(a, b, 4));
        assertFalse(overlap(b, c, 4));
        assertFalse(overlap(a, c, 4));
    }

    @Test
    public void deterministicAcrossRuns() {
        List<MaskRect> in = List.of(
                new MaskRect("a", 10, 10, 310, 110, 3),
                new MaskRect("b", 20, 90, 320, 190, 1),
                new MaskRect("c", 30, 170, 330, 270, 2));
        List<Placement> first = MaskOverlapResolver.resolve(in, 0, 0, 1080, 2400, 6);
        List<Placement> second = MaskOverlapResolver.resolve(in, 0, 0, 1080, 2400, 6);
        assertEquals(first, second);
    }

    @Test
    public void oversizedMaskMarksUnresolved() {
        List<MaskRect> in = List.of(new MaskRect("tall", 0, 0, 300, 300, 1));
        List<Placement> out = MaskOverlapResolver.resolve(in, 0, 0, 1080, 200, 0);
        assertTrue(byId(out, "tall").unresolved());
    }

    @Test
    public void degenerateInputsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new MaskRect("x", 100, 0, 100, 50, 1));
        assertThrows(IllegalArgumentException.class,
                () -> new MaskRect("", 0, 0, 100, 50, 1));
        assertThrows(IllegalArgumentException.class,
                () -> MaskOverlapResolver.resolve(
                        List.of(new MaskRect("x", 0, 0, 100, 50, 1)), 0, 0, 100, 50, -1));
        assertThrows(IllegalArgumentException.class,
                () -> MaskOverlapResolver.resolve(
                        List.of(new MaskRect("x", 0, 0, 100, 50, 1)), 0, 0, 0, 50, 0));
    }
}
