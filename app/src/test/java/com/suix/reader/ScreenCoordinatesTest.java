package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class ScreenCoordinatesTest {
    @Test public void splitWindowAndRotationUsePhysicalPixels() {
        ScreenCoordinates screen = new ScreenCoordinates();
        assertTrue(screen.update(16,80,1440,3000,0,1460,1440,3200));
        assertEquals(16,screen.left());
        assertEquals(1460,screen.top());
        assertEquals(1440,screen.right());
        assertEquals(3080,screen.bottom());
        assertEquals(50,screen.localX(66));
        assertEquals(1380,screen.localY(1460));
        assertFalse(screen.update(16,80,1440,3000,0,1460,1440,3200));
        assertTrue(screen.update(0,0,3200,1440,0,0,3200,1440));
        assertEquals(1440,screen.bottom());
    }

    @Test public void offscreenContentKeepsItsSpacingAndReturnsWithoutDrift() {
        ScreenCoordinates.Axis page = new ScreenCoordinates.Axis(175);
        long a = page.contentY(716), b = page.contentY(1039);
        assertEquals(541,a);
        page.move(-960);
        assertEquals(-244,page.screenY(a));
        assertEquals(323,page.screenY(b)-page.screenY(a));
        page.move(960);
        assertEquals(716,page.screenY(a));
    }

    @Test public void resizeRebindsEvenWhenSampleTimeIsUnchanged() {
        ScrollMotion motion = new ScrollMotion();
        ScrollMotion.Row row = new ScrollMotion.Row();
        motion.begin(100000000,120);
        motion.add(row,8,1100,100000000,true);
        motion.finish();
        motion.resetViewport(200);
        motion.begin(108000000,120);
        motion.add(row,8,422,100000000,true);
        motion.finish();
        assertEquals(422,row.shown());
    }
}
