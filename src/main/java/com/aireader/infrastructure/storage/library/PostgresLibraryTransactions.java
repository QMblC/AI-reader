package com.aireader.infrastructure.storage.library;

import com.aireader.application.port.LibraryException;
import com.aireader.application.port.LibraryTransactions;
import com.aireader.application.port.RequestQuotaExceededException;
import com.aireader.application.service.CacheKeys;
import com.aireader.domain.ReaderPrincipal;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static com.aireader.infrastructure.storage.library.PostgresLibraryRepository.ts;

/** All library mutations lock owner then session, including journal sequence allocation. */
@Component
@EnableConfigurationProperties(LibraryProperties.class)
public class PostgresLibraryTransactions implements LibraryTransactions {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final LibraryProperties properties;
    private final TransactionTemplate tx;
    public PostgresLibraryTransactions(JdbcTemplate jdbc, ObjectMapper json, Clock clock,
            LibraryProperties properties, PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.json=json; this.clock=clock; this.properties=properties; this.tx=new TransactionTemplate(manager);
    }
    public <T> T read(ReaderPrincipal principal, Supplier<T> action) {
        guard(principal);
        return tx.execute(status -> { lock(principal); reserve(principal); return action.get(); });
    }
    public Reply write(ReaderPrincipal principal, String key, String fingerprint, Supplier<Reply> action) {
        guard(principal);
        UUID operation;
        try {
            operation=UUID.fromString(key);
            if (!operation.toString().equalsIgnoreCase(key)) throw new IllegalArgumentException();
        } catch (Exception e) { throw new LibraryException(400,"IDEMPOTENCY_KEY_REQUIRED"); }
        try { return tx.execute(status -> {
            lock(principal);
            reserve(principal);
            var old=jdbc.query("""
                    SELECT fingerprint,response_status,response_body FROM library_operations
                    WHERE user_id=? AND operation_id=? AND expires_at>?
                    """, (rs,n) -> {
                if (!fingerprint.equals(rs.getString(1))) throw new LibraryException(409,"IDEMPOTENCY_CONFLICT");
                return new Reply(rs.getInt(2),decode(rs.getString(3)));
            },principal.userId(),operation,ts(clock.instant()));
            if (!old.isEmpty()) return old.getFirst();
            Reply reply=action.get();
            jdbc.update("""
                    INSERT INTO library_operations(user_id,operation_id,fingerprint,response_status,response_body,expires_at)
                    VALUES (?,?,?,?,?::jsonb,?) ON CONFLICT(user_id,operation_id) DO UPDATE SET
                    fingerprint=EXCLUDED.fingerprint,response_status=EXCLUDED.response_status,
                    response_body=EXCLUDED.response_body,expires_at=EXCLUDED.expires_at
                    """,principal.userId(),operation,fingerprint,reply.status(),encode(reply.body()),ts(clock.instant().plus(30,ChronoUnit.DAYS)));
            return reply;
        }); } catch (DuplicateKeyException e) { throw new LibraryException(409,"RESOURCE_ID_CONFLICT"); }
    }
    private void guard(ReaderPrincipal p) {
        if (p==null || p.userId()==null) throw new LibraryException(403,"ACCOUNT_REQUIRED");
        if (!properties.enabled()) throw new LibraryException(503,"LIBRARY_DISABLED");
    }
    private void reserve(ReaderPrincipal p) {
        Instant end=clock.instant().truncatedTo(ChronoUnit.MINUTES).plusSeconds(60);
        int changed=jdbc.update("""
                INSERT INTO api_usage(operation,subject,window_end,used) VALUES ('library',?,?,1)
                ON CONFLICT(operation,subject,window_end) DO UPDATE SET used=api_usage.used+1 WHERE api_usage.used<?
                """,CacheKeys.hash("user",p.userId().toString()),ts(end),properties.requestsPerMinute());
        if (changed==0) throw new RequestQuotaExceededException("LIBRARY_RATE_LIMIT",Math.max(1,end.getEpochSecond()-clock.instant().getEpochSecond()));
    }
    private void lock(ReaderPrincipal p) {
        var users=jdbc.query("SELECT status,auth_revocation_pending FROM users WHERE id=? FOR UPDATE",(rs,n) -> {
            if (!"ACTIVE".equals(rs.getString(1))) throw new LibraryException(403,"ACCOUNT_BLOCKED");
            if (rs.getBoolean(2)) throw new LibraryException(503,"ACCOUNT_ACTION_PENDING");
            return true;
        },p.userId());
        if (users.isEmpty()) throw new LibraryException(401,"ACCESS_INVALID");
        var sessions=jdbc.query("""
                SELECT id FROM guest_sessions WHERE id=? AND user_id=? AND app_id=? AND cache_scope=?
                    AND revoked_at IS NULL AND expires_at>? FOR UPDATE
                """,(rs,n) -> rs.getObject(1,UUID.class),p.sessionId(),p.userId(),p.appId(),p.cacheScope(),ts(clock.instant()));
        if (sessions.isEmpty()) throw new LibraryException(401,"ACCESS_INVALID");
    }
    public long publish(UUID user,String type,UUID id,long revision,Object payload,boolean deleted) {
        jdbc.update("INSERT INTO library_sync_state(user_id) VALUES (?) ON CONFLICT DO NOTHING",user);
        long sequence=jdbc.queryForObject("UPDATE library_sync_state SET last_sequence=last_sequence+1 WHERE user_id=? RETURNING last_sequence",Long.class,user);
        Object data=deleted?Map.of("id",id,"revision",revision,"deletedAt",clock.instant()):payload;
        jdbc.update("""
                INSERT INTO library_changes(user_id,sequence,entity_type,entity_id,entity_revision,operation,payload,created_at)
                VALUES (?,?,?,?,?,?,?::jsonb,?)
                """,user,sequence,type,id,revision,deleted?"DELETE":"UPSERT",encode(data),ts(clock.instant()));
        if (deleted) jdbc.update("""
                INSERT INTO library_entity_tombstones(user_id,entity_type,entity_id,entity_revision,deleted_at) VALUES (?,?,?,?,?)
                ON CONFLICT(user_id,entity_type,entity_id) DO UPDATE SET entity_revision=EXCLUDED.entity_revision,deleted_at=EXCLUDED.deleted_at
                """,user,type,id,revision,ts(clock.instant()));
        else jdbc.update("DELETE FROM library_entity_tombstones WHERE user_id=? AND entity_type=? AND entity_id=?",user,type,id);
        return sequence;
    }
    public boolean wasDeleted(UUID user,String type,UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM library_entity_tombstones WHERE user_id=? AND entity_type=? AND entity_id=?)",Boolean.class,user,type,id));
    }
    public List<Change> tombstones(UUID user,int limit) {
        return jdbc.query("SELECT * FROM library_entity_tombstones WHERE user_id=? ORDER BY entity_type,entity_id LIMIT ?",
                (rs,n)->new Change(0,rs.getString("entity_type"),rs.getObject("entity_id",UUID.class),rs.getLong("entity_revision"),"DELETE",
                        Map.of("id",rs.getObject("entity_id",UUID.class),"revision",rs.getLong("entity_revision"),"deletedAt",rs.getTimestamp("deleted_at").toInstant())),user,limit);
    }
    public int snapshotEntityLimit() { return properties.snapshotMaxEntities(); }
    public Object createSnapshot(UUID user,List<Change> entities) {
        if (entities.size()>properties.snapshotMaxEntities()) throw new LibraryException(413,"SYNC_SNAPSHOT_TOO_LARGE");
        String payload=encode(entities);
        if (payload.getBytes(StandardCharsets.UTF_8).length>properties.snapshotMaxBytes()) throw new LibraryException(413,"SYNC_SNAPSHOT_TOO_LARGE");
        UUID id=UUID.randomUUID();
        long watermark=watermark(user);
        jdbc.update("INSERT INTO library_sync_snapshots(id,user_id,high_watermark,payload,expires_at) VALUES (?,?,?,?::jsonb,?)",
                id,user,watermark,payload,ts(clock.instant().plusSeconds(900)));
        return snapshotPage(user,id,null,200);
    }
    public Object snapshotPage(UUID user,UUID id,String cursor,int limit) {
        int offset=0;
        if (cursor!=null) {
            var token=cursor(cursor);
            if (!user.toString().equals(token.path("user").asText()) || !id.toString().equals(token.path("snapshot").asText())) badCursor();
            if (!token.path("offset").isIntegralNumber() || !token.path("offset").canConvertToInt()) badCursor();
            offset=token.path("offset").asInt();
            if (offset<0) badCursor();
        }
        final int start=offset;
        var result=jdbc.query("SELECT payload,high_watermark,expires_at FROM library_sync_snapshots WHERE id=? AND user_id=?",
                (rs,n) -> {
                    if (!rs.getTimestamp(3).toInstant().isAfter(clock.instant())) throw new LibraryException(410,"SYNC_SNAPSHOT_EXPIRED");
                    JsonNode all=decode(rs.getString(1));
                    if (start>all.size()) badCursor();
                    var page=new ArrayList<JsonNode>(); int bytes=0; int end=start;
                    while (end<all.size() && page.size()<limit) {
                        JsonNode item=all.get(end); int size=item.toString().getBytes(StandardCharsets.UTF_8).length;
                        if (!page.isEmpty() && bytes+size>1024*1024) break;
                        page.add(item); bytes+=size; end++;
                    }
                    String next=end<all.size()?token(Map.of("user",user,"snapshot",id,"offset",end)):null;
                    return new SnapshotPage(id,rs.getLong(2),rs.getTimestamp(3).toInstant(),page,next,changesCursor(user,rs.getLong(2)));
                },id,user);
        if (result.isEmpty()) throw new LibraryException(410,"SYNC_SNAPSHOT_EXPIRED");
        return result.getFirst();
    }
    public Object changes(UUID user,String cursor,int limit) {
        long after=0; long upper=watermark(user);
        if (cursor!=null) {
            JsonNode c=cursor(cursor);
            if (!user.toString().equals(c.path("user").asText()) || !c.path("after").isIntegralNumber() || !c.path("after").canConvertToLong()) badCursor();
            after=c.path("after").asLong();
            if (c.has("upper")) {
                if (!c.path("upper").isIntegralNumber() || !c.path("upper").canConvertToLong()) badCursor();
                upper=c.path("upper").asLong();
            }
        }
        long retained=jdbc.query("SELECT retained_after FROM library_sync_state WHERE user_id=?",(rs,n)->rs.getLong(1),user).stream().findFirst().orElse(0L);
        if (after<retained) throw new LibraryException(410,"SYNC_CURSOR_EXPIRED");
        if (after<0 || upper<after || upper>watermark(user)) badCursor();
        var rows=jdbc.query("""
                SELECT * FROM library_changes WHERE user_id=? AND sequence>? AND sequence<=? ORDER BY sequence LIMIT ?
                """,(rs,n)->new Change(rs.getLong("sequence"),rs.getString("entity_type"),rs.getObject("entity_id",UUID.class),
                        rs.getLong("entity_revision"),rs.getString("operation"),decode(rs.getString("payload"))),user,after,upper,limit+1);
        var page=new ArrayList<Change>(); int bytes=0;
        for (Change row:rows) {
            int size=encode(row).getBytes(StandardCharsets.UTF_8).length;
            if (!page.isEmpty() && (page.size()>=limit || bytes+size>1024*1024)) break;
            page.add(row); bytes+=size;
        }
        boolean more=page.size()<rows.size();
        long nextAfter=more?page.getLast().sequence():upper;
        String next=token(more?Map.of("user",user,"after",nextAfter,"upper",upper):Map.of("user",user,"after",nextAfter));
        return new ChangesPage(page,next,more,upper);
    }
    public long watermark(UUID user) {
        return jdbc.query("SELECT last_sequence FROM library_sync_state WHERE user_id=?",(rs,n)->rs.getLong(1),user).stream().findFirst().orElse(0L);
    }
    public String changesCursor(UUID user,long after) { return token(Map.of("user",user,"after",after)); }
    @Scheduled(fixedDelayString="${app.library.maintenance-interval:1h}",initialDelayString="${app.library.maintenance-interval:1h}")
    public void cleanup() {
        if (!properties.enabled()) return;
        jdbc.update("DELETE FROM library_operations WHERE expires_at<=?",ts(clock.instant()));
        jdbc.update("DELETE FROM library_sync_snapshots WHERE expires_at<=?",ts(clock.instant()));
        // Same user-first lock as writes; snapshots protect their following delta until expiry.
        var users=jdbc.query("SELECT DISTINCT user_id FROM library_changes WHERE created_at<=?",(rs,n)->rs.getObject(1,UUID.class),ts(clock.instant().minus(30,ChronoUnit.DAYS)));
        for (UUID user:users) tx.executeWithoutResult(status -> {
            jdbc.query("SELECT id FROM users WHERE id=? FOR UPDATE",rs->{},user);
            Long cutoff=jdbc.queryForObject("""
                    SELECT COALESCE(MAX(sequence),0) FROM library_changes WHERE user_id=? AND created_at<=?
                    AND sequence<=COALESCE((SELECT MIN(high_watermark) FROM library_sync_snapshots WHERE user_id=? AND expires_at>?),9223372036854775807)
                    """,Long.class,user,ts(clock.instant().minus(30,ChronoUnit.DAYS)),user,ts(clock.instant()));
            jdbc.update("UPDATE library_sync_state SET retained_after=GREATEST(retained_after,?) WHERE user_id=?",cutoff,user);
            jdbc.update("DELETE FROM library_changes WHERE user_id=? AND sequence<=?",user,cutoff);
        });
    }
    private void badCursor() { throw new LibraryException(400,"INVALID_CURSOR"); }
    private JsonNode cursor(String value) {
        try {
            if (value.length()>4096) badCursor();
            JsonNode node=json.readTree(Base64.getUrlDecoder().decode(value));
            if (node==null || !node.isObject()) badCursor();
            return node;
        } catch (IllegalArgumentException|JsonProcessingException e) { throw new LibraryException(400,"INVALID_CURSOR"); }
        catch (java.io.IOException e) { throw new LibraryException(400,"INVALID_CURSOR"); }
    }
    private String token(Object value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(encode(value).getBytes(StandardCharsets.UTF_8)); }
    private String encode(Object value) {
        if (value==null) return null;
        try { return json.writeValueAsString(value); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    private JsonNode decode(String value) {
        if (value==null) return null;
        try { return json.readTree(value); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    public record SnapshotPage(UUID snapshotId,long highWatermark,Instant expiresAt,List<JsonNode> items,String nextCursor,String changesCursor) { }
    public record ChangesPage(List<Change> items,String nextCursor,boolean hasMore,long highWatermark) { }
}
