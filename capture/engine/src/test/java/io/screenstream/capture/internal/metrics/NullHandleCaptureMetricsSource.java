package io.screenstream.capture.internal.metrics;

import io.screenstream.capture.CaptureMetrics;
import io.screenstream.capture.CaptureMetricsSource;

public final class NullHandleCaptureMetricsSource implements CaptureMetricsSource {
    // Intentional platform-null fixture: exercises the Kotlin boundary without weakening its non-null contract.
    @SuppressWarnings({"NullableProblems", "TextBlockMigration"})
    @Override
    public AutoCloseable subscribe(Observer observer) {
        observer.onMetricsChanged(new CaptureMetrics(10, 20, 30));
        return null;
    }
}
