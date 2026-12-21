package app.qingyi;

import app.qingyi.translation.*;
import java.util.*;
import java.util.function.Consumer;
import org.junit.Test;
import static org.junit.Assert.*;

public class TranslationsTest {
    private static class Manual implements Engine {
        final List<Consumer<String>> callbacks = new ArrayList<>();
        public void translate(String source, Consumer<String> reply) { callbacks.add(reply); }
        public void cancel() {}
        public void close() {}
    }
    private final Manual engine = new Manual();
    private final List<Boolean> outcomes = new ArrayList<>();
    private final Translations queue = new Translations(engine,outcomes::add);

    @Test public void lateReplyCannotCrossWindowsEvenWhenTextMatches() {
        queue.request(List.of("open"),0);
        queue.clear();
        queue.request(List.of("open"),2);
        engine.callbacks.get(0).accept("打开");
        assertNull(queue.get("open"));
        engine.callbacks.get(1).accept("营业中");
        assertEquals("营业中",queue.get("open"));
        assertEquals(List.of(true),outcomes);
    }
    @Test public void boundedDeduplicationAndNoObsoleteBacklog() {
        queue.request(List.of("A","A","B","C"),0);
        assertEquals(2,engine.callbacks.size());
        engine.callbacks.get(0).accept("甲");
        queue.request(List.of("D","A"),3000);
        assertEquals(3,engine.callbacks.size());
        engine.callbacks.get(2).accept("丁");
        assertNull(queue.get("C"));
        assertEquals("丁",queue.get("D"));
    }
    @Test public void nullBlankUntranslatedRepliesCannotProduceCovers() {
        queue.request(List.of("hello","goodbye"),0);
        engine.callbacks.get(0).accept(" ");
        engine.callbacks.get(1).accept(null);
        assertNull(queue.get("hello"));
        queue.request(List.of("hello","goodbye"),1000);
        assertEquals(2,engine.callbacks.size());
        queue.request(List.of("hello"),31000);
        engine.callbacks.get(2).accept("hello");
        assertNull(queue.get("hello"));
        assertEquals(List.of(false,false,false),outcomes);
        queue.request(List.of("hello"),62000);
        assertEquals(3,engine.callbacks.size());
    }
}
