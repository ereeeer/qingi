package app.qingyi.translation;

import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Exact text cache scoped to one window. The queue contains only current demand. */
public final class Translations implements AutoCloseable {
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private final LinkedHashMap<String,String> cache = new LinkedHashMap<>(64,0.75f,true);
    private final Set<String> pending = new HashSet<>();
    private final LinkedHashMap<String,Long> retry = new LinkedHashMap<>();
    private final Engine engine;
    private final Consumer<Boolean> completed;
    private int epoch;

    public Translations(Engine engine, Consumer<Boolean> completed) {
        this.engine = engine;
        this.completed = completed;
    }
    public String get(String source) { return cache.get(source); }

    public void request(Collection<String> demand, long now) {
        for (String source : demand) {
            if (pending.size() >= 2) return;
            if (cache.containsKey(source) || pending.contains(source)
                    || retry.getOrDefault(source,0L) > now) continue;
            pending.add(source);
            int ticket = epoch;
            engine.translate(source, text -> {
                if (ticket != epoch || !pending.remove(source)) return;
                boolean ok = text != null && text.length() <= 4000 && !text.equals(source)
                        && HAN.matcher(text).find();
                if (ok) {
                    cache.put(source,text.strip());
                    trim(cache);
                    retry.remove(source);
                } else {
                    // Require a later observation before retrying. Limit to two attempts per window.
                    retry.put(source, retry.containsKey(source) ? Long.MAX_VALUE : now+30000);
                    trim(retry);
                }
                completed.accept(ok);
            });
        }
    }
    private static void trim(LinkedHashMap<?,?> map) {
        if (map.size() > 192) map.remove(map.keySet().iterator().next());
    }
    public void clear() {
        epoch++;
        engine.cancel();
        pending.clear();
        cache.clear();
        retry.clear();
    }
    @Override public void close() { clear(); engine.close(); }
}
