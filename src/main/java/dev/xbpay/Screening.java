package dev.xbpay;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 名单筛查：命中只会转人工，绝不自动放行；受限地区直接拒绝。 */
public final class Screening {
    /** QZ 属于 ISO 3166 用户自定义代码段，此处代表虚构的受限地区。 */
    private static final Set<String> BLOCKED_COUNTRIES = Set.of("QZ");
    private static final Set<String> NOISE = Set.of("LTD", "LIMITED", "CO", "COMPANY", "INC", "LLC", "PTE", "PTY", "CORP", "CORPORATION", "GMBH", "SA", "THE");
    private static final double THRESHOLD = 0.90;

    private record Listed(String id, String name, List<String> tokens) {
    }

    private final List<Listed> list;

    public Screening() {
        list = Db.resource("/watchlist.csv").lines().filter(l -> !l.isBlank() && !l.startsWith("#"))
                .map(l -> l.split(",", 2)).map(p -> new Listed(p[0], p[1], tokens(p[1]))).toList();
    }

    public record Result(boolean blocked, List<String> hits) {
    }

    public Result screen(String debtor, PaymentRequest r) {
        if (BLOCKED_COUNTRIES.contains(r.country()) || BLOCKED_COUNTRIES.contains(r.creditorBic().substring(4, 6))) {
            return new Result(true, List.of("收款地或收款行位于受限地区"));
        }
        List<String> hits = new ArrayList<>();
        check("付款人", debtor, hits);
        check("收款人", r.creditorName(), hits);
        check("地址", r.street() + " " + r.town(), hits);
        check("附言", r.remittance(), hits);
        return new Result(false, hits);
    }

    private void check(String field, String text, List<String> hits) {
        List<String> words = tokens(text);
        for (Listed item : list) {
            double score = similarity(item.tokens(), words);
            if (score >= THRESHOLD) hits.add("%s疑似命中 %s %s（相似度 %.0f%%）".formatted(field, item.id(), item.name(), score * 100));
        }
    }

    static List<String> tokens(String text) {
        String s = Normalizer.normalize(text, Normalizer.Form.NFKD).replaceAll("\\p{M}", "").toUpperCase(Locale.ROOT);
        return Arrays.stream(s.split("[^A-Z0-9]+")).filter(w -> !w.isEmpty() && !NOISE.contains(w)).toList();
    }

    /** 名单中每个词找最相近的词取平均：不受词序影响，也能在长附言里找到嵌入的名称。 */
    static double similarity(List<String> listed, List<String> words) {
        if (listed.isEmpty() || words.isEmpty()) return 0;
        double sum = 0;
        for (String l : listed) sum += words.stream().mapToDouble(w -> jaroWinkler(l, w)).max().orElse(0);
        double joined = jaroWinkler(String.join("", listed), String.join("", words)); // 防止用空格拆词绕过
        return Math.max(sum / listed.size(), joined);
    }

    static double jaroWinkler(String a, String b) {
        if (a.equals(b)) return 1;
        int window = Math.max(0, Math.max(a.length(), b.length()) / 2 - 1);
        boolean[] ua = new boolean[a.length()];
        boolean[] ub = new boolean[b.length()];
        int m = 0;
        for (int i = 0; i < a.length(); i++) {
            for (int j = Math.max(0, i - window); j < Math.min(b.length(), i + window + 1); j++) {
                if (!ub[j] && a.charAt(i) == b.charAt(j)) {
                    ua[i] = ub[j] = true;
                    m++;
                    break;
                }
            }
        }
        if (m == 0) return 0;
        int t = 0;
        for (int i = 0, j = 0; i < a.length(); i++) {
            if (!ua[i]) continue;
            while (!ub[j]) j++;
            if (a.charAt(i) != b.charAt(j++)) t++;
        }
        double jaro = ((double) m / a.length() + (double) m / b.length() + (m - t / 2.0) / m) / 3;
        int prefix = 0;
        while (prefix < Math.min(4, Math.min(a.length(), b.length())) && a.charAt(prefix) == b.charAt(prefix)) prefix++;
        return jaro + prefix * 0.1 * (1 - jaro);
    }
}
