package dev.neoprotect.audit;

public record AuditEntry(
    long id,
    long time,
    String world,
    int x,
    int y,
    int z,
    String actorUuid,
    String actorName,
    ActionType action,
    String subject,
    String beforeState,
    String afterState,
    byte[] beforeData,
    byte[] afterData,
    String metadata,
    String rollbackId
) {
    public static AuditEntry create(
        String world,
        int x,
        int y,
        int z,
        String actorUuid,
        String actorName,
        ActionType action,
        String subject,
        String beforeState,
        String afterState,
        byte[] beforeData,
        byte[] afterData,
        String metadata
    ) {
        return new AuditEntry(
            0L,
            System.currentTimeMillis(),
            world,
            x,
            y,
            z,
            actorUuid,
            actorName,
            action,
            subject,
            beforeState,
            afterState,
            beforeData,
            afterData,
            metadata,
            null
        );
    }
}
