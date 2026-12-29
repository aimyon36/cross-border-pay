package dev.xbpay;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** 可拨快的时钟（秒），用于演示跨日到账。 */
public final class SimClock {
    public static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private final LongSupplier base;
    private final AtomicLong offset = new AtomicLong();

    public SimClock(LongSupplier base) {
        this.base = base;
    }

    public static SimClock system() {
        return new SimClock(() -> System.currentTimeMillis() / 1000);
    }

    public static SimClock fixed(String beijingTime) {
        long at = java.time.LocalDateTime.parse(beijingTime).atZone(BEIJING).toEpochSecond();
        return new SimClock(() -> at);
    }

    public long now() {
        return base.getAsLong() + offset.get();
    }

    public void advance(long seconds) {
        if (seconds <= 0 || seconds > 30 * 86400L) throw new AppException("快进时长无效");
        offset.addAndGet(seconds);
    }

    public static ZonedDateTime at(long epoch) {
        return Instant.ofEpochSecond(epoch).atZone(BEIJING);
    }
}
