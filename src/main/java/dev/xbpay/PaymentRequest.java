package dev.xbpay;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 付款要素。amount 与 equivalentCny 二选一：前者固定收款方到账金额，后者按市场中间价折算出到账金额。
 */
public record PaymentRequest(String customer, String creditorName, String creditorAccount, String creditorBic,
                             String country, String town, String street, String currency,
                             BigDecimal amount, BigDecimal equivalentCny, String purpose, String remittance, Preference preference) {

    public enum Preference { CHEAPEST, BALANCED, FASTEST }

    // SWIFT 报文通用字符集；中文等字符无法经代理行网络传递。
    private static final Pattern LATIN = Pattern.compile("[A-Za-z0-9/\\-?:().,'+ ]*");
    private static final Pattern BIC = Pattern.compile("[A-Z0-9]{4}[A-Z]{2}[A-Z0-9]{2}([A-Z0-9]{3})?");
    private static final BigDecimal MAX = new BigDecimal("100000000");

    public PaymentRequest {
        customer = text(customer, "付款客户", 40, true);
        creditorName = latin(text(creditorName, "收款人名称", 140, true), "收款人名称");
        creditorAccount = text(creditorAccount, "收款账号", 34, true).toUpperCase(Locale.ROOT);
        creditorBic = text(creditorBic, "收款行 BIC", 11, true).toUpperCase(Locale.ROOT);
        country = text(country, "收款国家/地区", 2, true).toUpperCase(Locale.ROOT);
        town = latin(text(town, "收款人城市", 35, true), "收款人城市");
        street = latin(text(street, "收款人街道", 70, false), "收款人街道");
        currency = text(currency, "收款币种", 3, true).toUpperCase(Locale.ROOT);
        purpose = text(purpose, "业务种类", 4, true).toUpperCase(Locale.ROOT);
        remittance = latin(text(remittance, "附言", 140, false), "附言");
        preference = preference == null ? Preference.BALANCED : preference;
        if (!BIC.matcher(creditorBic).matches()) throw new AppException("收款行 BIC 格式不正确");
        if (!creditorAccount.matches("[A-Z0-9]{4,34}")) throw new AppException("收款账号只能包含字母和数字");
        if (!country.matches("[A-Z]{2}")) throw new AppException("国家/地区代码应为两位字母");
        if (!purpose.matches("[A-Z0-9]{1,4}")) throw new AppException("业务种类代码格式不正确");
        if ((amount == null) == (equivalentCny == null)) throw new AppException("到账金额与等值人民币须填写其中一项");
        check(amount == null ? equivalentCny : amount, amount == null ? "CNY" : currency);
    }

    private static void check(BigDecimal value, String currency) {
        if (value.signum() <= 0 || value.compareTo(MAX) > 0) throw new AppException("金额超出允许范围");
        if (value.stripTrailingZeros().scale() > digits(currency)) throw new AppException("金额小数位过多");
    }

    static int digits(String currency) {
        try {
            return Currency.getInstance(currency).getDefaultFractionDigits();
        } catch (IllegalArgumentException e) {
            throw new AppException("币种代码无效");
        }
    }

    private static String text(String value, String label, int max, boolean required) {
        String v = value == null ? "" : value.strip();
        if (required && v.isEmpty()) throw new AppException("请填写" + label);
        if (v.length() > max) throw new AppException(label + "过长");
        return v;
    }

    private static String latin(String value, String label) {
        if (!LATIN.matcher(value).matches()) throw new AppException(label + "请使用英文或拼音，跨境报文不支持中文等字符");
        return value;
    }
}
