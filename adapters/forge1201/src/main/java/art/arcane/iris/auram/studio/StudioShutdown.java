package art.arcane.iris.auram.studio;

import java.util.concurrent.CompletableFuture;

/** Short, independent revocations must not queue behind generation or run callbacks on Forge. */
public final class StudioShutdown {
    private StudioShutdown() {}

    public static CompletableFuture<Void> async(String action, Runnable operation) {
        return CompletableFuture.runAsync(operation, task -> {
            Thread thread = new Thread(task, "Auram Iris Studio " + action);
            thread.setDaemon(true);
            thread.start();
        });
    }

    public static void warn(String stage, Throwable failure) {
        System.getLogger("irisworldgen").log(System.Logger.Level.WARNING,
                "Iris Studio " + stage + " (" + diagnostic(failure, 0) + ")");
    }

    // Transport exceptions can contain credentials, paths or arbitrary author content.
    // Keep exception types and source locations, including cleanup errors, never messages.
    static String diagnostic(Throwable failure, int depth) {
        if (depth == 4) return "…";
        String detail = failure.getClass().getName();
        StackTraceElement[] trace = failure.getStackTrace();
        if (trace.length != 0) {
            var at = trace[0];
            detail += " at " + at.getClassName() + "." + at.getMethodName() + ":" + at.getLineNumber();
        }
        if (failure.getCause() != null) detail += " caused by " + diagnostic(failure.getCause(), depth + 1);
        Throwable[] suppressed = failure.getSuppressed();
        for (int i = 0; i < Math.min(2, suppressed.length); i++) {
            detail += " suppressed " + diagnostic(suppressed[i], depth + 1);
        }
        return detail;
    }
}
