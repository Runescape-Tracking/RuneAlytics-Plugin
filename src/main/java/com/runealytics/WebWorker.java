package com.runealytics;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The plugin's own background thread for work that waits for the website.
 * RuneLite has one shared worker for all plugins, so a slow answer must never
 * hold that one up. The thread ends by itself when there is nothing to do.
 */
@Singleton
public class WebWorker extends ScheduledThreadPoolExecutor {
    @Inject
    public WebWorker() {
        super(1, r -> {
            Thread t = new Thread(r, "RuneAlytics-Web");
            t.setDaemon(true);
            return t;
        });
        setKeepAliveTime(30, TimeUnit.SECONDS);
        allowCoreThreadTimeOut(true);
        setRemoveOnCancelPolicy(true);
    }
}
