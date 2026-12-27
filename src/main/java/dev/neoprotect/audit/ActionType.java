package dev.neoprotect.audit;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

public enum ActionType {
    BLOCK_BREAK,
    BLOCK_PLACE,
    BLOCK_CHANGE,
    CONTAINER,
    ENTITY_KILL,
    ENTITY_SPAWN,
    ITEM_DROP,
    ITEM_PICKUP,
    CHAT,
    COMMAND,
    LOGIN,
    LOGOUT;

    public boolean isWorldChange() {
        return this == BLOCK_BREAK || this == BLOCK_PLACE || this == BLOCK_CHANGE || this == CONTAINER;
    }

    public static Set<ActionType> parseFilter(String value) {
        EnumSet<ActionType> result = EnumSet.noneOf(ActionType.class);

        for (String raw : value.split(",")) {
            String token = raw.trim().toLowerCase(Locale.ROOT);
            switch (token) {
                case "block":
                case "blocks":
                    result.addAll(EnumSet.of(BLOCK_BREAK, BLOCK_PLACE, BLOCK_CHANGE));
                    break;
                case "+block":
                case "place":
                case "placement":
                case "block-place":
                    result.add(BLOCK_PLACE);
                    break;
                case "-block":
                case "break":
                case "block-break":
                    result.add(BLOCK_BREAK);
                    break;
                case "change":
                case "block-change":
                    result.add(BLOCK_CHANGE);
                    break;
                case "container":
                case "containers":
                case "inventory":
                    result.add(CONTAINER);
                    break;
                case "entity":
                case "entities":
                    result.addAll(EnumSet.of(ENTITY_KILL, ENTITY_SPAWN));
                    break;
                case "kill":
                case "entity-kill":
                    result.add(ENTITY_KILL);
                    break;
                case "spawn":
                case "entity-spawn":
                    result.add(ENTITY_SPAWN);
                    break;
                case "item":
                case "items":
                    result.addAll(EnumSet.of(ITEM_DROP, ITEM_PICKUP));
                    break;
                case "drop":
                case "item-drop":
                    result.add(ITEM_DROP);
                    break;
                case "pickup":
                case "item-pickup":
                    result.add(ITEM_PICKUP);
                    break;
                case "chat":
                    result.add(CHAT);
                    break;
                case "command":
                case "commands":
                    result.add(COMMAND);
                    break;
                case "session":
                case "sessions":
                    result.addAll(EnumSet.of(LOGIN, LOGOUT));
                    break;
                case "login":
                    result.add(LOGIN);
                    break;
                case "logout":
                    result.add(LOGOUT);
                    break;
                default:
                    try {
                        result.add(valueOf(token.toUpperCase(Locale.ROOT).replace('-', '_')));
                    } catch (IllegalArgumentException var10) {
                        throw new IllegalArgumentException("未知动作：" + raw);
                    }
            }
        }

        return result;
    }
}
