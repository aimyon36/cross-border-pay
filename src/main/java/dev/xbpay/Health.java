package dev.xbpay;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/** 通道健康度：近 20 笔成功率，连续失败 3 次熔断 10 分钟。 */
public final class Health {
    private static final int WINDOW = 20;
    private static final int TRIP = 3;
    private static final long PAUSE = 600;

    private static final class Stats {
        final Deque<Boolean> recent = new ArrayDeque<>();
        int consecutiveFailures;
        long openUntil;
    }

    private final Map<String, Stats> stats = new HashMap<>();

    public synchronized void record(String channel, boolean ok, long now) {
        Stats s = stats.computeIfAbsent(channel, k -> new Stats());
        s.recent.add(ok);
        if (s.recent.size() > WINDOW) s.recent.poll();
        s.consecutiveFailures = ok ? 0 : s.consecutiveFailures + 1;
        if (s.consecutiveFailures >= TRIP) {
            s.openUntil = now + PAUSE;
            s.consecutiveFailures = 0;
        }
    }

    public synchronized boolean paused(String channel, long now) {
        Stats s = stats.get(channel);
        return s != null && now < s.openUntil;
    }

    /** 加入 10 笔成功的先验，避免样本过少时剧烈波动。 */
    public synchronized double successRate(String channel) {
        Stats s = stats.get(channel);
        if (s == null) return 1;
        return (s.recent.stream().filter(ok -> ok).count() + 10.0) / (s.recent.size() + 10);
    }
}
