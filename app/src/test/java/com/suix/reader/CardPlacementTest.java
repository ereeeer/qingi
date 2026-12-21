package com.suix.reader;
import org.junit.Test;
import static org.junit.Assert.*;
import static com.suix.reader.CardPlacement.Box;

public class CardPlacementTest {
    private final Box screen = new Box(0, 0, 400, 800);
    private final Box card = new Box(12, 100, 388, 302);
    private final Box title = new Box(26, 122, 122, 151);

    @Test public void onlyExplicitBoundedNativeCardsQualify() {
        assertTrue(CardPlacement.qualifies("androidx.cardview.widget.CardView",null,card,screen,2,false,false));
        assertTrue(CardPlacement.qualifies("android.view.ViewGroup","app:id/account_card",card,screen,2,false,false));
        assertFalse(CardPlacement.qualifies("android.view.ViewGroup","app:id/card_number",card,screen,2,false,false));
        assertFalse(CardPlacement.qualifies("androidx.cardview.widget.CardView",null,screen,screen,2,false,false));
        assertFalse(CardPlacement.qualifies("androidx.cardview.widget.CardView",null,card,screen,2,true,false));
        assertFalse(CardPlacement.qualifies("androidx.cardview.widget.CardView",null,card,screen,2,false,true));
        assertFalse(CardPlacement.qualifies("androidx.cardview.widget.CardView",null,card,screen,0,false,false));
    }
    @Test public void shareCardMotionAcrossFastAndReverseSwipe() {
        for(int d : new int[]{-183,116,-37,0}) {
            Box moved=CardPlacement.follow(card,title,title.offset(0,d));
            assertEquals(card.offset(0,d),moved);
            assertEquals(title.top()-card.top(),title.top()+d-moved.top());
        }
    }
    @Test public void changedLineMetricDoesNotResizeCard() {
        assertEquals(card.offset(0,-35),CardPlacement.follow(card,title,new Box(26,87,122,120)));
    }
    @Test public void eyeButtonReservesSameRowButNotOtherCards() {
        Box eye=new Box(177,124,201,149);
        assertEquals(171,CardPlacement.reserveRight(title,382,eye,6));
        Box adjacentCard=new Box(185,173,400,240);
        assertEquals(382,CardPlacement.reserveRight(title,382,adjacentCard,6));
        assertEquals(122,CardPlacement.reserveRight(title,382,new Box(124,116,150,166),6));
    }
    @Test public void canUseWhitespaceButNotExpandIntoNextWidget() {
        int limit=CardPlacement.reserveBottom(26,171,title,296,new Box(26,194,360,224),6);
        assertEquals(188,limit);
        assertTrue(CardPlacement.fits(124,186,limit));
        assertFalse(CardPlacement.fits(124,189,limit));
        assertFalse(CardPlacement.fits(124,124,limit));
        assertEquals(296,CardPlacement.reserveBottom(26,171,title,296,new Box(200,170,360,198),6));
    }
    @Test public void unmeasuredOrClippedAncestorCannotBecomeLayoutSlot() {
        assertFalse(CardPlacement.qualifies("androidx.cardview.widget.CardView",null,
                new Box(12,-22,388,100),screen,2,false,false));
        assertFalse(CardPlacement.qualifies("androidx.cardview.widget.CardView",null,
                new Box(12,0,388,220),screen,2,false,false));
        assertFalse(card.contains(new Box(380,122,440,151)));
    }
}
