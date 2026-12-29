package dev.xbpay;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

/** 市场中间价：1 单位外币兑人民币。固定的模拟值，不代表真实行情。 */
public final class FxRates {
    private static final Map<String, BigDecimal> MID = Map.of(
            "CNY", BigDecimal.ONE, "HKD", new BigDecimal("0.9000"), "SGD", new BigDecimal("5.4500"),
            "USD", new BigDecimal("7.0000"), "THB", new BigDecimal("0.2150"), "AED", new BigDecimal("1.9060"));

    private FxRates() {
    }

    public static BigDecimal mid(String currency) {
        BigDecimal rate = MID.get(currency);
        if (rate == null) throw new AppException("暂不支持币种 " + currency);
        return rate;
    }

    /** 把等值人民币折算成到账金额。 */
    public static BigDecimal targetFor(PaymentRequest r) {
        mid(r.currency());
        int digits = PaymentRequest.digits(r.currency());
        BigDecimal target = r.amount() != null ? r.amount().setScale(digits)
                : r.equivalentCny().divide(mid(r.currency()), digits, RoundingMode.HALF_UP);
        if (target.signum() <= 0) throw new AppException("折算后的到账金额过小");
        return target;
    }
}
