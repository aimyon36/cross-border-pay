package dev.xbpay;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** 选路：先按硬性条件排除，再对可用通道按费用、时效、稳定性打分。 */
public final class Router {
    static final BigDecimal PLATFORM_FEE = new BigDecimal("10.00");

    /** debit 为客户总扣款 = principal（含汇差的本金）+ channelFee + platformFee。 */
    public record Route(String channel, String name, boolean eligible, List<String> reasons, BigDecimal rate, BigDecimal principal,
                        BigDecimal channelFee, BigDecimal platformFee, BigDecimal debit, BigDecimal cost, long arrivesAt,
                        double successRate, double score, List<String> tags) {
    }

    private final Collection<Channel> channels;
    private final Health health;

    public Router(Collection<Channel> channels, Health health) {
        this.channels = channels;
        this.health = health;
    }

    public List<Route> route(PaymentRequest r, BigDecimal target, boolean corporate, long now, Set<String> excluded) {
        BigDecimal mid = FxRates.mid(r.currency());
        List<Route> all = channels.stream().map(c -> price(c.spec(), r, target, mid, corporate, now, excluded)).toList();
        List<Route> usable = all.stream().filter(Route::eligible).toList();
        List<Route> out = new ArrayList<>();
        for (Route x : usable) out.add(scored(x, usable, r.preference(), now));
        out.sort(Comparator.comparingDouble(Route::score).reversed().thenComparing(Route::debit).thenComparing(Route::channel));
        all.stream().filter(x -> !x.eligible()).forEach(out::add);
        return out;
    }

    private Route price(ChannelSpec s, PaymentRequest r, BigDecimal target, BigDecimal mid, boolean corporate, long now, Set<String> excluded) {
        BigDecimal market = target.multiply(mid);
        BigDecimal rate = mid.multiply(BigDecimal.ONE.add(s.fxSpread()));
        BigDecimal principal = target.multiply(rate).setScale(2, RoundingMode.HALF_UP);
        BigDecimal fee = s.flatFee().add(market.multiply(s.feeRate())).setScale(2, RoundingMode.HALF_UP);
        BigDecimal debit = principal.add(fee).add(PLATFORM_FEE);
        List<String> reasons = new ArrayList<>();
        if (s.blocked() != null) reasons.add(s.blocked());
        if (!s.currencies().contains(r.currency())) reasons.add("不支持 " + r.currency());
        if (!s.servesCountry(r.country())) reasons.add("未覆盖 " + r.country());
        if (corporate && !s.corporate()) reasons.add("仅限个人汇款");
        if (!corporate && !s.personal()) reasons.add("仅限企业客户");
        if (market.compareTo(s.maxCny()) > 0) reasons.add("超过单笔限额 ¥" + s.maxCny().toPlainString());
        if (excluded.contains(s.id())) reasons.add("本笔已尝试失败");
        if (health.paused(s.id(), now)) reasons.add("近期连续失败，暂停使用");
        return new Route(s.id(), s.name(), reasons.isEmpty(), reasons, rate, principal, fee, PLATFORM_FEE, debit,
                debit.subtract(market).setScale(2, RoundingMode.HALF_UP), s.settlesAt(now), health.successRate(s.id()), 0, List.of());
    }

    /** 贵出付款金额的 1% 记满分惩罚；慢到 1 天对 10 秒的倍数记满分惩罚。用绝对尺度，几元的差价不会左右结果。 */
    private static Route scored(Route x, List<Route> usable, PaymentRequest.Preference p, long now) {
        double minCost = usable.stream().mapToDouble(r -> r.cost().doubleValue()).min().orElseThrow();
        double minTime = usable.stream().mapToDouble(r -> logTime(r, now)).min().orElseThrow();
        double market = x.debit().subtract(x.cost()).doubleValue();
        double cost = Math.min(1, (x.cost().doubleValue() - minCost) / Math.max(0.01, market * 0.01));
        double time = Math.min(1, (logTime(x, now) - minTime) / Math.log(8640));
        double wCost = switch (p) { case CHEAPEST -> 0.8; case BALANCED -> 0.5; case FASTEST -> 0.1; };
        double wTime = 0.9 - wCost;
        double score = 100 * (1 - wCost * cost - wTime * time - 0.1 * Math.min(1, (1 - x.successRate()) * 5));
        List<String> tags = new ArrayList<>();
        if (x.cost().doubleValue() == minCost) tags.add("费用最低");
        if (logTime(x, now) == minTime) tags.add("到账最快");
        return new Route(x.channel(), x.name(), true, x.reasons(), x.rate(), x.principal(), x.channelFee(), x.platformFee(), x.debit(),
                x.cost(), x.arrivesAt(), x.successRate(), Math.round(score * 10) / 10.0, tags);
    }

    /** 时效取对数：10 秒与 1 分钟的差别，不应被“1 天”的量级抹平，也不应反过来被放大。 */
    private static double logTime(Route r, long now) {
        return Math.log(Math.max(1, r.arrivesAt() - now));
    }
}
