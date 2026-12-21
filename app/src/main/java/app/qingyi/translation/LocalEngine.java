package app.qingyi.translation;

import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.nl.translate.*;
import java.util.function.Consumer;

public final class LocalEngine implements Engine {
    private final Translator translator = Translation.getClient(new TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.CHINESE).build());
    private int generation;

    public void prepare(Consumer<Boolean> ready) {
        translator.downloadModelIfNeeded(new DownloadConditions.Builder().build())
                .addOnCompleteListener(task -> ready.accept(task.isSuccessful()));
    }

    @Override public void translate(String source, Consumer<String> reply) {
        int current = generation;
        translator.translate(source).addOnCompleteListener(task -> {
            if (current == generation) reply.accept(task.isSuccessful() ? task.getResult() : null);
        });
    }
    @Override public void cancel() { generation++; }
    @Override public void close() { cancel(); translator.close(); }
}
