package dev.neoprotect.audit;

import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

public final class QueryParser {
    private QueryParser() {
    }

    public static QueryParser.Parsed parse(String input, QueryParser.Defaults defaults) {
        long since = defaults.since();
        String world = defaults.world();
        Integer radius = defaults.radius();
        int page = 1;
        Set<String> users = new LinkedHashSet<>();
        Set<ActionType> actions = EnumSet.noneOf(ActionType.class);
        Set<String> include = new LinkedHashSet<>();
        Set<String> exclude = new LinkedHashSet<>();
        boolean explicitTime = false;
        boolean explicitRadius = false;
        if (input != null && !input.isBlank()) {
            for (String token : input.trim().split("\\s+")) {
                int separator = token.indexOf(58);
                if (separator < 1) {
                    if (!token.equalsIgnoreCase("#global")) {
                        throw new IllegalArgumentException("参数应使用 key:value 格式，收到：" + token);
                    }

                    world = null;
                    radius = null;
                    explicitRadius = true;
                } else {
                    String key = token.substring(0, separator).toLowerCase(Locale.ROOT);
                    String value = token.substring(separator + 1);
                    if (value.isBlank()) {
                        throw new IllegalArgumentException("参数缺少值：" + key + ":");
                    }

                    switch (key) {
                        case "u":
                        case "user":
                        case "users":
                            addCsv(users, value, false);
                            break;
                        case "t":
                        case "time":
                            since = TimeParser.parseSince(value, defaults.now());
                            explicitTime = true;
                            break;
                        case "r":
                        case "radius":
                            if (value.equalsIgnoreCase("#global")) {
                                world = null;
                                radius = null;
                            } else {
                                radius = parsePositive(value, "radius");
                            }

                            explicitRadius = true;
                            break;
                        case "a":
                        case "action":
                            actions.addAll(ActionType.parseFilter(value));
                            break;
                        case "i":
                        case "include":
                            addCsv(include, value, true);
                            break;
                        case "e":
                        case "exclude":
                            addCsv(exclude, value, true);
                            break;
                        case "w":
                        case "world":
                        case "#world":
                            world = normalizeWorld(value);
                            break;
                        case "p":
                        case "page":
                            page = Math.max(1, parsePositive(value, "page"));
                            break;
                        default:
                            throw new IllegalArgumentException("未知参数：" + key);
                    }
                }
            }
        }

        AuditQuery query = AuditQuery.builder()
            .since(since)
            .world(world)
            .position(defaults.x(), defaults.y(), defaults.z())
            .radius(radius)
            .users(users)
            .actions(actions)
            .include(include)
            .exclude(exclude)
            .page(page)
            .limit(defaults.limit())
            .build();
        return new QueryParser.Parsed(query, explicitTime, explicitRadius);
    }

    private static void addCsv(Set<String> target, String raw, boolean normalizeId) {
        for (String part : raw.split(",")) {
            String value = part.trim().toLowerCase(Locale.ROOT);
            if (!value.isEmpty()) {
                target.add(normalizeId ? normalizeSubject(value) : value);
            }
        }
    }

    private static String normalizeSubject(String value) {
        return !value.startsWith("#") && !value.contains(":") ? "minecraft:" + value : value;
    }

    private static String normalizeWorld(String value) {
        return value.contains(":") ? value.toLowerCase(Locale.ROOT) : "minecraft:" + value.toLowerCase(Locale.ROOT);
    }

    private static int parsePositive(String value, String name) {
        try {
            int number = Integer.parseInt(value);
            if (number < 0) {
                throw new NumberFormatException();
            } else {
                return number;
            }
        } catch (NumberFormatException var3) {
            throw new IllegalArgumentException((name.equals("radius") ? "半径" : "页码") + "无效：" + value);
        }
    }

    public static record Defaults(long now, long since, String world, Integer x, Integer y, Integer z, Integer radius, int limit) {
    }

    public static record Parsed(AuditQuery query, boolean explicitTime, boolean explicitRadius) {
    }
}
