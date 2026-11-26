package de.ara.dpdokumenttracker;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

final class TrackerMonitor implements AutoCloseable {
    private static final Logger LOG = TrackerLogger.getLogger();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final CountDownLatch stopping = new CountDownLatch(1);

    void start(Runnable task) {
        // A single task owns all cycles and cleanup, even if the executor later replaces its thread.
        worker.execute(task);
        worker.shutdown(); // Only the already submitted task may run.
    }

    void repeat(Runnable check) {
        try {
            while (stopping.getCount() != 0) {
                check.run();
                if (stopping.await(2, TimeUnit.MINUTES)) break;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        stopping.countDown();
        worker.shutdown();
        try {
            if (!worker.awaitTermination(90, TimeUnit.SECONDS)) {
                LOG.warning("Monitor shutdown timed out; interrupting worker");
                worker.shutdownNow();
                if (!worker.awaitTermination(5, TimeUnit.SECONDS)) {
                    LOG.severe("Monitor worker still running; browser cleanup could not be confirmed");
                }
            }
        } catch (InterruptedException interrupted) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
