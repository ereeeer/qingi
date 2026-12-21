package com.suix.reader;

import org.junit.Test;
import static org.junit.Assert.*;

public class ReverseTraceTest {
    static final long MS = 1_000_000L;
    static final int[] TOP = {330, 830, 1330};
    static final int[] PATH = {0, -80, -160, -112, -64, -64, -64, -64, -64, -64, -64};
    static final class Page {
        final ScrollMotion motion = new ScrollMotion();
        final ScrollMotion.Row[] rows = {new ScrollMotion.Row(), new ScrollMotion.Row(), new ScrollMotion.Row()};
        void frame(int tick, int offset, int projected, int lag, int directCount) {
            long now = (1000 + tick * 8L) * MS;
            motion.begin(now,120);
            for(int i=0;i<3;i++) {
                boolean direct = i < directCount;
                motion.add(rows[i],42,TOP[i]+(direct?offset:projected),direct?now:now-lag*MS,direct);
            }
            motion.finish();
        }
    }

    @Test public void olderSharedProjectionCannotOutvoteNewerReversal() {
        Page page = new Page();
        int peak=0;
        for(int t=0;t<PATH.length;t++) {
            boolean delayed = t==3 || t==4;
            page.frame(t, PATH[t], delayed?-200:PATH[t],delayed?4:0,delayed?1:3);
            for(int i=0;i<3;i++) {
                int error=page.rows[i].shown()-(TOP[i]+PATH[t]);

                peak=Math.max(peak,Math.abs(error));
            }
        }
        assertEquals("peak vertical error in px",0,peak);
    }

    @Test public void freshStopBeatsTwoLateProjectionsAndDoesNotCoast() {
        Page page = new Page();
        page.frame(0, 0, 0, 0, 3);
        page.frame(1, -80, -80, 0, 3);
        page.frame(2, -80, -127, 4, 1);
        for (int i=0;i<3;i++) assertEquals(TOP[i]-80,page.rows[i].shown());
    }

    @Test public void newerContainerAndIsolatedLargeJumpKeepTheirExistingGuards() {
        Page page = new Page();
        page.frame(0, 0, 0, 0, 3);
        page.frame(1, 500, -40, 4, 1);
        assertEquals(TOP[1]-40,page.rows[1].shown());
        page.motion.begin(1016*MS,120);
        page.motion.add(page.rows[0],42,TOP[0]+12,1012*MS,true);
        for(int i=1;i<3;i++) page.motion.add(page.rows[i],42,TOP[i]-80,1016*MS,false);
        page.motion.finish();
        assertEquals(TOP[1]-80,page.rows[1].shown());
    }

    @Test public void conflictingLiveNodesAreNotTreatedAsOneConfirmedPage() {
        Page page = new Page();
        page.frame(0,0,0,0,3);
        page.motion.begin(1008*MS,120);
        page.motion.add(page.rows[0],42,TOP[0]+48,1008*MS,true);
        page.motion.add(page.rows[1],42,TOP[1]-48,1007*MS,true);
        page.motion.add(page.rows[2],42,TOP[2],1004*MS,false);
        page.motion.finish();
        for(int i=0;i<3;i++) assertEquals(TOP[i], page.rows[i].shown());
    }

    @Test public void directRowMayBeAnywhereAtEitherDirectionAndDifferentRefreshRates() {
        for (int hz : new int[]{60,90,120}) for (int sign : new int[]{-1,1})
            for (int leader=0;leader<3;leader++) for (int lag : new int[]{0,1,4,7}) {
                Page page = new Page();
                for (int t=0;t<PATH.length;t++) {
                    long now = 1000*MS + t*1_000_000_000L/hz;
                    page.motion.begin(now,hz);
                    for (int i=0;i<3;i++) {
                        boolean direct = i==leader || t<3 || t>4;
                        int y = TOP[i]+sign*(direct ? PATH[t] : -200);
                        page.motion.add(page.rows[i],42,y,direct ? now : now-lag*MS,direct);
                    }
                    page.motion.finish();
                    for (int i=0;i<3;i++)
                        assertEquals(TOP[i]+sign*PATH[t],page.rows[i].shown());
                }
            }
    }
}
