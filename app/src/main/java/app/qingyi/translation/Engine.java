package app.qingyi.translation;

import java.util.function.Consumer;

public interface Engine extends AutoCloseable {
    /** Main thread callback. A null result means leave the source untouched. */
    void translate(String source, Consumer<String> reply);
    void cancel();
    @Override void close();
}
