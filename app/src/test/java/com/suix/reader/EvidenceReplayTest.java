package com.suix.reader;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

public final class EvidenceReplayTest {
    static final long MS=1_000_000L;
    final ScrollMotion m=new ScrollMotion();
    final ScrollMotion.Row[] r={new ScrollMotion.Row(),new ScrollMotion.Row(),new ScrollMotion.Row(),new ScrollMotion.Row()};
    void draw(int now,int at,int group,int[] y,boolean exact){
        m.begin(now*MS,120);
        for(int j=0;j<y.length;j++) m.add(r[j],group,y[j],at*MS,exact);
        m.finish();
    }
    void source(int i,int y,int t){r[i].original(y,t*MS,t*MS+500000);}
    @Test public void delayedGeometryDoesNotUndoThePage(){
        draw(1000,1000,38,new int[]{100,800},true);
        draw(1016,1016,38,new int[]{165,865},true);
        source(1,850,1002); source(1,830,1009);
        draw(1024,1016,38,new int[]{165,865},true);
        assertEquals(165,r[0].shown());
        assertEquals(865,r[1].shown());
    }
    @Test public void newerIndependentReadCanStillRecoverThePage(){
        draw(1000,1000,38,new int[]{100,800},true);
        draw(1016,1016,38,new int[]{165,865},true);
        source(1,891,1022); source(1,918,1032);
        draw(1040,1016,38,new int[]{165,865},true);
        assertEquals(218,r[0].shown());
        assertEquals(918,r[1].shown());
    }
    final int[] old={611,1291,2036,2413};
    @Test public void report3497LocalResidualIsRemovedWithoutMovingTheNeighbors() {
        draw(65540,65540,48871,old,false);
        source(2,1971,65542); source(0,611,65556); source(1,1291,65556);
        source(2,1971,65557); source(3,2413,65557);
        draw(65559,65540,48871,old,false);
        assertEquals(1971,r[2].shown());
        assertEquals(611,r[0].shown());
        assertEquals(1291,r[1].shown());
        assertEquals(2413,r[3].shown());
        draw(65592,65540,48871,old,false);
        assertEquals(1971,r[2].shown());
        m.begin(65600*MS,120);
        m.add(r[0],48871,641,65600*MS,true);
        m.add(r[1],48871,1321,65600*MS,true);
        m.add(r[2],48871,2036,65540*MS,false);
        m.add(r[3],48871,2413,65540*MS,false);
        m.finish();
        assertEquals(2001,r[2].shown());
        assertEquals(2443,r[3].shown());
    }
    @Test public void duplicateTimestampsCannotConfirmTheLocalRepair() {
        draw(65540,65540,48871,old,false);
        source(0,611,65557);source(1,1291,65557);source(2,1971,65557);source(2,1971,65557);
        draw(65559,65540,48871,old,false);
        assertEquals(2036,r[2].shown());
    }
    @Test public void conflictsAmongFreshPeersPreventLocalRepair() {
        draw(65540,65540,48871,old,false);
        source(2,1971,65542);source(0,611,65557);source(1,1291,65557);source(2,1971,65557);source(3,2386,65557);
        draw(65559,65540,48871,old,false);
        assertEquals(2036,r[2].shown());
    }
    @Test public void peersFromAPriorTickCannotConfirmLocalCorrection() {
        draw(65540,65540,48871,old,false);
        source(2,1971,65542);source(0,611,65543);source(1,1291,65543);source(2,1971,65557);
        draw(65559,65540,48871,old,false);
        assertEquals(2036,r[2].shown());
    }
}
