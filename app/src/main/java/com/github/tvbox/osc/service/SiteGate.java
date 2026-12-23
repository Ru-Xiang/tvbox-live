package com.github.tvbox.osc.service;

import java.util.HashMap;
import java.util.Map;

/** 每轮独立。失败数加在途请求最多为二，避免并发验证在熔断前打满同一站点。 */
final class SiteGate {
    private final Map<String, Site> sites = new HashMap<>();

    synchronized Site site(String key) {
        if (key == null) return new Site();
        Site value = sites.get(key);
        if (value == null) {
            value = new Site();
            sites.put(key, value);
        }
        return value;
    }

    static final class Site {
        private int pending, failures;

        synchronized boolean enter() throws InterruptedException {
            while (failures < 2 && pending + failures >= 2) wait();
            if (blocked()) return false;
            pending++;
            return true;
        }

        synchronized void leave(boolean connected, boolean unreachable) {
            pending--;
            if (connected) failures = 0;
            else if (unreachable) failures++;
            notifyAll();
        }

        synchronized boolean blocked() { return failures >= 2; }
        synchronized boolean confirming() { return failures == 1; }
    }
}
