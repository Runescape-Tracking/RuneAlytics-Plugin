package com.runealytics;

import okhttp3.MediaType;

public final class RuneAlyticsHttp {
    public static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private RuneAlyticsHttp() {
    }

    /** The website is busy, updating or asks to wait: says nothing about whether a login is right. */
    static boolean isTemporary(int code) {
        return code == 408 || code == 429 || code >= 500;
    }
}
