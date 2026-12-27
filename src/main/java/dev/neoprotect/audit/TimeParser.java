package dev.neoprotect.audit;

import java.time.Duration;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TimeParser {
    private static final Pattern PART = Pattern.compile("(\\d+)(mo|[smhdwy])");

    private TimeParser() {
    }

    public static Duration parseDuration(String input) {
        String value = input.toLowerCase(Locale.ROOT).replace(",", "").replace(" ", "");
        if (value.isBlank()) {
            throw new IllegalArgumentException("时间不能为空");
        } else {
            Matcher matcher = PART.matcher(value);
            long seconds = 0L;
            int end = 0;

            try {
                while (matcher.find()) {
                    if (matcher.start() != end) {
                        throw new IllegalArgumentException("时间格式无效：" + input);
                    }

                    long amount = Long.parseLong(matcher.group(1));
                    seconds = Math.addExact(seconds, Math.multiplyExact(amount, secondsPerUnit(matcher.group(2))));
                    end = matcher.end();
                }

                if (end != value.length()) {
                    throw new IllegalArgumentException("时间格式无效：" + input);
                } else {
                    return Duration.ofSeconds(seconds);
                }
            } catch (NumberFormatException | ArithmeticException var8) {
                throw new IllegalArgumentException("时间数值过大：" + input, var8);
            }
        }
    }

    public static long parseSince(String input, long now) {
        try {
            return Math.max(0L, Math.subtractExact(now, parseDuration(input).toMillis()));
        } catch (ArithmeticException var4) {
            return 0L;
        }
    }

    private static long secondsPerUnit(String unit) {
        return switch (unit) {
            case "s" -> 1L;
            case "m" -> 60L;
            case "h" -> 3600L;
            case "d" -> 86400L;
            case "w" -> 604800L;
            case "mo" -> 2592000L;
            case "y" -> 31536000L;
            default -> throw new IllegalArgumentException("未知时间单位：" + unit);
        };
    }
}
