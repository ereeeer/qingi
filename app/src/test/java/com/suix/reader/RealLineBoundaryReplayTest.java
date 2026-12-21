package com.suix.reader;
import java.lang.reflect.Method;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public final class RealLineBoundaryReplayTest {
    // Call the current production policy. For the old version's different API,
    // this adapter mirrors ReadingOverlay's actual call and its no-extra-clip rule.
    private static int reduction(int start,int full,int limit,int top,int bottom,int oldPitch) throws Exception {
        Method m;
        try {
            m=ReadingFrame.class.getDeclaredMethod("paintBottom",int.class,int.class,int.class,int.class,int.class);
        } catch(NoSuchMethodException old) {
            return Math.min(full,ReadingFrame.fullLineBottom(start,oldPitch,limit));
        }
        return (int)m.invoke(null,start,full,limit,top,bottom);
    }
    @Test public void shorterFinalLineAlreadyFitsAndMustNotDisappear() throws Exception {
        assertEquals(95,reduction(0,95,95,64,95,32));
    }
    @Test public void mixedMetricsUseActualLineEdgeNotFirstPitch() throws Exception {
        assertEquals(138,reduction(100,211,155,138,174,32));
    }
    @Test public void noReadableLineUnderAControlMeansNoMask() throws Exception {
        assertEquals(100,reduction(100,211,135,100,140,32));
    }
    @Test public void exactBoundaryBetweenTwoLinesDoesNotCutPreviousOne() throws Exception {
        assertEquals(138,reduction(100,211,138,100,138,32));
    }
    @Test public void clipAboveLayoutAndFullUnclippedLayoutAreStable() throws Exception {
        assertEquals(100,reduction(100,211,94,100,140,32));
        assertEquals(211,reduction(100,211,236,172,211,32));
    }

    @Test public void randomVariableLineHeightsNeverClipAPreviousCompleteLine() throws Exception {
        java.util.SplittableRandom rng=new java.util.SplittableRandom(174623L);
        for(int trial=0;trial<640;trial++) {
            int[] edges=new int[2+rng.nextInt(9)];
            edges[0]=rng.nextInt(-400,800);
            for(int i=1;i<edges.length;i++) edges[i]=edges[i-1]+rng.nextInt(19,49);
            int start=edges[0], end=edges[edges.length-1], pitch=edges[1]-start;
            for(int limit=start-3;limit<=end+3;limit++) {
                int target=start, crossing=0;
                for(int j=1;j<edges.length;j++) {
                    if(edges[j]>limit) { crossing=j-1; break; }
                    target=edges[j]; crossing=Math.min(j,edges.length-2);
                }
                int upper=edges[crossing], lower=edges[crossing+1];
                assertEquals(target,reduction(start,end,limit,upper,lower,pitch));
            }
        }
    }
}
