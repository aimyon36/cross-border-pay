package dev.xbpay;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;

/** 通道的能力与价格。全部是便于演示的模拟参数，不是各机构的真实费率或限额。 */
public record ChannelSpec(String id, String name, Set<String> currencies, Set<String> countries, boolean corporate, boolean personal,
                          BigDecimal maxCny, BigDecimal flatFee, BigDecimal feeRate, BigDecimal fxSpread,
                          long etaSeconds, int openHour, int closeHour, String blocked) {

    private static final Set<String> ALL = Set.of();

    static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    public static List<ChannelSpec> catalog() {
        return List.of(
                new ChannelSpec("CIPS", "CIPS 人民币跨境支付", Set.of("CNY"), ALL, true, true,
                        d("50000000"), d("30"), d("0.0002"), d("0"), 600, 0, 24, null),
                new ChannelSpec("CORRESPONDENT", "代理行电汇", Set.of("CNY", "HKD", "SGD", "USD", "THB", "AED"), ALL, true, true,
                        d("50000000"), d("230"), d("0.0010"), d("0.0030"), 86400, 9, 17, null),
                new ChannelSpec("FPS_LINK", "跨境支付通", Set.of("CNY", "HKD"), Set.of("HK"), false, true,
                        d("10000"), d("0"), d("0"), d("0.0020"), 10, 0, 24, null),
                new ChannelSpec("LOCAL_PARTNER", "本地付款合作机构", Set.of("HKD", "SGD", "USD", "THB"), Set.of("HK", "SG", "US", "TH"), true, true,
                        d("500000"), d("15"), d("0.0035"), d("0.0025"), 1800, 0, 24, null),
                new ChannelSpec("CBDC_BRIDGE", "多边数字货币桥", Set.of("CNY", "HKD", "THB", "AED"), Set.of("HK", "TH", "AE"), true, false,
                        d("20000000"), d("20"), d("0.0010"), d("0.0010"), 60, 0, 24, null),
                new ChannelSpec("STABLECOIN", "稳定币结算", Set.of("USD", "HKD", "SGD"), ALL, true, false,
                        d("5000000"), d("10"), d("0.0010"), d("0.0010"), 120, 0, 24, "合规策略：境内主体不可使用稳定币通道"));
    }

    public boolean servesCountry(String country) {
        return countries.isEmpty() || countries.contains(country);
    }

    /** 24 小时通道视为全天候；其余只在工作日的营业时段处理。未计入法定节假日。 */
    public long nextOpen(long now) {
        if (openHour == 0 && closeHour == 24) return now;
        ZonedDateTime t = SimClock.at(now);
        while (!isOpen(t)) {
            boolean beforeOpen = isWorkday(t) && t.getHour() < openHour;
            t = (beforeOpen ? t : t.plusDays(1)).withHour(openHour).withMinute(0).withSecond(0);
        }
        return t.toEpochSecond();
    }

    private boolean isOpen(ZonedDateTime t) {
        return isWorkday(t) && t.getHour() >= openHour && t.getHour() < closeHour;
    }

    private static boolean isWorkday(ZonedDateTime t) {
        return t.getDayOfWeek() != DayOfWeek.SATURDAY && t.getDayOfWeek() != DayOfWeek.SUNDAY;
    }

    public long settlesAt(long now) {
        return nextOpen(now) + etaSeconds;
    }
}
