package app.qingyi;

import app.qingyi.tracking.*;
import java.util.List;
import org.junit.Test;
import static app.qingyi.tracking.Scene.*;
import static org.junit.Assert.*;

public class TrackerTest {
    private final Tracker tracker = new Tracker();
    private final Key key = new Key("cell-1","What a lovely day.");
    private final Box viewport = new Box(0,80,500,800);
    private Reading row(Key id,int y) {
        return new Reading(id,new Box(20,y,480,y+100).inside(viewport),viewport,100);
    }
    private List<Anchor> measure(Reading... readings) {
        return tracker.measure(new Scene(77,500,900,List.of(readings),List.of()));
    }

    @Test public void slowFastInertiaReverseStopUseMeasuredOffsetsOnly() {
        for (int y : new int[]{600,599,596,584,460,270,120,65,49,45,45,46,95,170,170,170,390,740}) {
            List<Anchor> visible = measure(row(key,y));
            assertEquals(1,visible.size());
            Anchor a = visible.get(0);
            assertEquals(new Box(20,y,480,y+100),a.whole());
            assertEquals(a.whole().inside(viewport),a.visible());
        }
    }
    @Test public void clippedNodeWithNoHeightHintKeepsPreviousLayout() {
        measure(row(key,92));
        Reading clipped = new Reading(key,new Box(20,80,480,104),viewport,0);
        assertEquals(new Box(20,4,480,104),measure(clipped).get(0).whole());
        assertTrue(measure().isEmpty());
    }
    @Test public void providerReportingOnlyVisibleSizeDoesNotReflowTheParagraph() {
        measure(row(key,100));
        Reading clipped = new Reading(key,new Box(20,80,480,114),viewport,34);
        Anchor a = measure(clipped).get(0);
        assertEquals(14,a.whole().top());
        assertEquals(100,a.whole().height());
        assertEquals(34,a.visible().height());
    }
    @Test public void fixedHeaderAndScrollingBodyMoveIndependently() {
        Key header = new Key("fixed","What a lovely day.");
        for (int y : new int[]{280,187,201,205}) {
            List<Anchor> visible = measure(row(header,85),row(key,y));
            assertEquals(2,visible.size());
            assertEquals(85,visible.get(0).whole().top());
            assertEquals(y,visible.get(1).whole().top());
        }
    }
    @Test public void adjacentItemsMayTouchButNeverOverlap() {
        Key neighbor = new Key("cell-2","What a lovely day.");
        assertEquals(2,measure(row(key,280),row(neighbor,380)).size());
        assertEquals(1,measure(row(key,280),row(neighbor,379)).size());
        assertEquals(2,measure(row(key,280),row(neighbor,381)).size());
    }
    @Test public void recycledNodeMustNotInheritPriorTextOrSize() {
        measure(row(key,90));
        Key changed = new Key("cell-1","Very different.");
        Reading replacement = new Reading(changed,new Box(20,80,480,130),viewport,50);
        Anchor a = measure(replacement).get(0);
        assertEquals(changed,a.key());
        assertEquals(50,a.whole().height());
    }
    @Test public void imageAndEditableObstaclesAreNeverCovered() {
        Scene scene = new Scene(77,500,900,List.of(row(key,200)),List.of(new Box(0,180,220,210)));
        assertTrue(tracker.measure(scene).isEmpty());
    }
    @Test public void noAnchorForInternalScrollWithNoObservableOffset() {
        assertTrue(measure(new Reading(key,viewport,viewport,2200)).isEmpty());
    }
}
