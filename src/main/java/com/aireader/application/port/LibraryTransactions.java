package com.aireader.application.port;

import com.aireader.domain.ReaderPrincipal;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

public interface LibraryTransactions {
    record Reply(int status, Object body) { }
    record Change(long sequence, String entityType, UUID entityId, long entityRevision, String operation, Object payload) { }
    <T> T read(ReaderPrincipal principal, Supplier<T> action);
    Reply write(ReaderPrincipal principal, String key, String fingerprint, Supplier<Reply> action);
    long publish(UUID user, String type, UUID id, long revision, Object payload, boolean deleted);
    boolean wasDeleted(UUID user, String type, UUID id);
    List<Change> tombstones(UUID user, int limit);
    Object createSnapshot(UUID user, List<Change> entities);
    Object snapshotPage(UUID user, UUID snapshotId, String cursor, int limit);
    Object changes(UUID user, String cursor, int limit);
    int snapshotEntityLimit();
}
