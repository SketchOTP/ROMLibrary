package com.animus.romshelf;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.util.Log;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class RomUpdateJob extends JobService {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Map<Integer, Future<?>> running = new HashMap<>();
    private final Map<Integer, JobParameters> active = new HashMap<>();

    @Override public boolean onStartJob(JobParameters job) {
        RomUpdates updates = new RomUpdates(this);
        boolean publisherRetry = job.getJobId() == RomUpdates.PUBLISHER_RETRY;
        active.put(job.getJobId(), job);
        running.put(job.getJobId(), worker.submit(() -> {
            String status;
            try {
                status = publisherRetry
                    ? updates.retryPublishers(Thread.currentThread()::isInterrupted)
                    : updates.check(Thread.currentThread()::isInterrupted);
            }
            catch (RuntimeException error) {
                Log.w("RomUpdateJob", "Release check failed", error);
                status = "Release check failed";
            }
            if (!Thread.currentThread().isInterrupted()) {
                updates.prefs.edit().putString(publisherRetry ? "quota_retry_status" : "status", status).apply();
                Log.i("RomUpdateJob", status.split("\n", 3)[0]);
                new android.os.Handler(getMainLooper()).post(() -> {
                    if (active.get(job.getJobId()) != job) return;
                    active.remove(job.getJobId());
                    running.remove(job.getJobId());
                    jobFinished(job, false);
                    if (!active.containsKey(RomUpdates.PUBLISHER_RETRY)) {
                        updates.schedulePublisherRetry(publisherRetry);
                    }
                });
            }
        }));
        return true;
    }

    @Override public boolean onStopJob(JobParameters job) {
        active.remove(job.getJobId());
        Future<?> task = running.remove(job.getJobId());
        if (task != null) task.cancel(true);
        return true;
    }

    @Override public void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
