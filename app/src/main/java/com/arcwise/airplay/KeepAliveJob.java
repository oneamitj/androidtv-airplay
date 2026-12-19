package com.arcwise.airplay;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/**
 * Starts AirPlay if it is not running. Scheduled as a persisted periodic job, which the system restores after a
 * restart by itself: on TVs whose firmware withholds the boot broadcasts from other apps (TCL), this is what
 * brings AirPlay back within 15 minutes of power-on.
 */
public class KeepAliveJob extends JobService {
    private static final int ID = 7000;

    static void schedule(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null || js.getPendingJob(ID) != null) return;
        js.schedule(new JobInfo.Builder(ID, new ComponentName(c, KeepAliveJob.class))
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build());
    }

    @Override public boolean onStartJob(JobParameters p) {
        if (!AirPlayService.running) {
            try { AirPlayService.start(this); android.util.Log.i("KeepAliveJob", "started AirPlay"); }
            catch (Exception e) { android.util.Log.e("KeepAliveJob", "could not start AirPlay", e); }
        }
        return false;
    }

    @Override public boolean onStopJob(JobParameters p) { return false; }
}
