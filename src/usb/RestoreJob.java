package cn.keyra.community.usb;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

public final class RestoreJob extends JobService {
    private volatile JobParameters current;
    static void schedule(Context context) {
        JobInfo job = new JobInfo.Builder(1724, new ComponentName(context, RestoreJob.class))
                .setOverrideDeadline(5000).setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build();
        context.getSystemService(JobScheduler.class).schedule(job);
    }
    @Override public boolean onStartJob(JobParameters params) {
        current = params;
        new Thread(() -> {
            Parking.Result r = Parking.run(this, Parking.Action.RESTORE);
            boolean retry = r == Parking.Result.OFFLINE || r == Parking.Result.PENDING_ON ||
                    r == Parking.Result.PENDING_OFF || r == Parking.Result.ERROR;
            if (current == params) jobFinished(params, retry);
        }, "usb-parking-restore").start();
        return true;
    }
    @Override public boolean onStopJob(JobParameters params) { current = null; return Parking.managed(this); }
}
