package dev.neoprotect.audit;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Set;

public record AuditQuery(
    long since,
    long until,
    String world,
    Integer x,
    Integer y,
    Integer z,
    Integer radius,
    Set<String> users,
    Set<ActionType> actions,
    Set<String> include,
    Set<String> exclude,
    AuditQuery.RollbackState rollbackState,
    boolean ascending,
    int page,
    int limit
) {
    public AuditQuery(
        long since,
        long until,
        String world,
        Integer x,
        Integer y,
        Integer z,
        Integer radius,
        Set<String> users,
        Set<ActionType> actions,
        Set<String> include,
        Set<String> exclude,
        AuditQuery.RollbackState rollbackState,
        boolean ascending,
        int page,
        int limit
    ) {
        users = immutable(users);
        actions = actions != null && !actions.isEmpty() ? Collections.unmodifiableSet(EnumSet.copyOf(actions)) : Collections.emptySet();
        include = immutable(include);
        exclude = immutable(exclude);
        rollbackState = rollbackState == null ? AuditQuery.RollbackState.ANY : rollbackState;
        page = Math.max(1, page);
        limit = Math.max(1, limit);
        this.since = since;
        this.until = until;
        this.world = world;
        this.x = x;
        this.y = y;
        this.z = z;
        this.radius = radius;
        this.users = users;
        this.actions = actions;
        this.include = include;
        this.exclude = exclude;
        this.rollbackState = rollbackState;
        this.ascending = ascending;
        this.page = page;
        this.limit = limit;
    }

    private static Set<String> immutable(Set<String> source) {
        return source != null && !source.isEmpty() ? Collections.unmodifiableSet(new LinkedHashSet<>(source)) : Collections.emptySet();
    }

    public AuditQuery.Builder toBuilder() {
        return new AuditQuery.Builder()
            .since(this.since)
            .until(this.until)
            .world(this.world)
            .position(this.x, this.y, this.z)
            .radius(this.radius)
            .users(this.users)
            .actions(this.actions)
            .include(this.include)
            .exclude(this.exclude)
            .rollbackState(this.rollbackState)
            .ascending(this.ascending)
            .page(this.page)
            .limit(this.limit);
    }

    public static AuditQuery.Builder builder() {
        return new AuditQuery.Builder();
    }

    public static final class Builder {
        private long since;
        private long until = Long.MAX_VALUE;
        private String world;
        private Integer x;
        private Integer y;
        private Integer z;
        private Integer radius;
        private Set<String> users = new LinkedHashSet<>();
        private Set<ActionType> actions = EnumSet.noneOf(ActionType.class);
        private Set<String> include = new LinkedHashSet<>();
        private Set<String> exclude = new LinkedHashSet<>();
        private AuditQuery.RollbackState rollbackState = AuditQuery.RollbackState.ANY;
        private boolean ascending;
        private int page = 1;
        private int limit = 50;

        public AuditQuery.Builder since(long value) {
            this.since = value;
            return this;
        }

        public AuditQuery.Builder until(long value) {
            this.until = value;
            return this;
        }

        public AuditQuery.Builder world(String value) {
            this.world = value;
            return this;
        }

        public AuditQuery.Builder position(Integer px, Integer py, Integer pz) {
            this.x = px;
            this.y = py;
            this.z = pz;
            return this;
        }

        public AuditQuery.Builder radius(Integer value) {
            this.radius = value;
            return this;
        }

        public AuditQuery.Builder users(Set<String> value) {
            this.users = new LinkedHashSet<>(value);
            return this;
        }

        public AuditQuery.Builder actions(Set<ActionType> value) {
            this.actions = value.isEmpty() ? EnumSet.noneOf(ActionType.class) : EnumSet.copyOf(value);
            return this;
        }

        public AuditQuery.Builder include(Set<String> value) {
            this.include = new LinkedHashSet<>(value);
            return this;
        }

        public AuditQuery.Builder exclude(Set<String> value) {
            this.exclude = new LinkedHashSet<>(value);
            return this;
        }

        public AuditQuery.Builder rollbackState(AuditQuery.RollbackState value) {
            this.rollbackState = value;
            return this;
        }

        public AuditQuery.Builder ascending(boolean value) {
            this.ascending = value;
            return this;
        }

        public AuditQuery.Builder page(int value) {
            this.page = value;
            return this;
        }

        public AuditQuery.Builder limit(int value) {
            this.limit = value;
            return this;
        }

        public AuditQuery build() {
            return new AuditQuery(
                this.since,
                this.until,
                this.world,
                this.x,
                this.y,
                this.z,
                this.radius,
                this.users,
                this.actions,
                this.include,
                this.exclude,
                this.rollbackState,
                this.ascending,
                this.page,
                this.limit
            );
        }
    }

    public static enum RollbackState {
        ANY,
        ACTIVE,
        ROLLED_BACK;
    }
}
