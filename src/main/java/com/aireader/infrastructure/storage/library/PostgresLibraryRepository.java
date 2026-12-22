package com.aireader.infrastructure.storage.library;

import com.aireader.application.port.LibraryRepository;
import com.aireader.domain.library.LibraryModels.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PostgresLibraryRepository implements LibraryRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public PostgresLibraryRepository(JdbcTemplate jdbc, ObjectMapper json) { this.jdbc = jdbc; this.json = json; }

    public Optional<Book> book(UUID user, UUID id) {
        return one("SELECT * FROM library_books WHERE user_id=? AND id=?", this::bookRow, user, id);
    }
    public Optional<Book> bookByHash(UUID user, String hash) {
        return one("SELECT * FROM library_books WHERE user_id=? AND content_sha256=?", this::bookRow, user, hash);
    }
    public boolean bookIdExists(UUID id) { return exists("library_books", id); }
    public void saveBook(UUID user, Book b) {
        jdbc.update("""
                INSERT INTO library_books(id,user_id,content_sha256,format,title,author,edition,is_favorite,
                    revision,created_at,updated_at,last_opened_at,deleted_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(id) DO UPDATE SET title=EXCLUDED.title,author=EXCLUDED.author,edition=EXCLUDED.edition,
                    is_favorite=EXCLUDED.is_favorite,revision=EXCLUDED.revision,updated_at=EXCLUDED.updated_at,
                    last_opened_at=EXCLUDED.last_opened_at,deleted_at=EXCLUDED.deleted_at
                WHERE library_books.user_id=EXCLUDED.user_id
                """, b.id(), user, b.contentSha256(), b.format(), b.title(), b.author(), b.edition(), b.isFavorite(),
                b.revision(), ts(b.createdAt()), ts(b.updatedAt()), ts(b.lastOpenedAt()), ts(b.deletedAt()));
    }
    public List<Book> books(UUID user, String status, Boolean favorite, String sort, String afterKey, UUID afterId, int limit) {
        var args = new ArrayList<Object>(); args.add(user);
        var sql = new StringBuilder("SELECT b.* FROM library_books b WHERE b.user_id=? AND b.deleted_at IS NULL");
        if (favorite != null) { sql.append(" AND b.is_favorite=?"); args.add(favorite); }
        if (status != null) {
            sql.append("""
                     AND COALESCE((SELECT r.status FROM reading_runs r WHERE r.user_id=b.user_id AND r.book_id=b.id
                       ORDER BY (r.status='READING') DESC, r.started_at DESC,r.ordinal DESC,r.id DESC LIMIT 1),'NOT_STARTED')=?
                    """); args.add(status);
        }
        if ("title".equals(sort)) {
            if (afterId != null) { sql.append(" AND (b.title COLLATE \"C\", b.id) > (? COLLATE \"C\", ?)"); args.add(afterKey); args.add(afterId); }
            sql.append(" ORDER BY b.title COLLATE \"C\", b.id");
        } else {
            if (afterId != null) { sql.append(" AND (COALESCE(b.last_opened_at, 'epoch'::timestamptz), b.id) < (?, ?)"); args.add(ts(Instant.parse(afterKey))); args.add(afterId); }
            sql.append(" ORDER BY COALESCE(b.last_opened_at, 'epoch'::timestamptz) DESC,b.id DESC");
        }
        sql.append(" LIMIT ?"); args.add(limit);
        return jdbc.query(sql.toString(), this::bookRow, args.toArray());
    }
    public Optional<Reading> reading(UUID user, UUID id) {
        return one("SELECT * FROM reading_runs WHERE user_id=? AND id=?", this::readingRow, user, id);
    }
    public Optional<Reading> currentReading(UUID user, UUID book) {
        return one("""
                SELECT * FROM reading_runs WHERE user_id=? AND book_id=?
                ORDER BY (status='READING') DESC, started_at DESC,ordinal DESC,id DESC LIMIT 1
                """, this::readingRow, user, book);
    }
    public List<Reading> readings(UUID user, UUID book) {
        return jdbc.query("SELECT * FROM reading_runs WHERE user_id=? AND book_id=? ORDER BY ordinal", this::readingRow, user, book);
    }
    public boolean readingIdExists(UUID id) { return exists("reading_runs", id); }
    public int nextOrdinal(UUID user, UUID book) {
        return jdbc.queryForObject("SELECT COALESCE(MAX(ordinal),0)+1 FROM reading_runs WHERE user_id=? AND book_id=?", Integer.class, user, book);
    }
    public void saveReading(UUID user, Reading r) {
        jdbc.update("""
                INSERT INTO reading_runs(id,user_id,book_id,ordinal,status,origin,started_at,ended_at,finished_at,
                    revision,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(id) DO UPDATE SET status=EXCLUDED.status,ended_at=EXCLUDED.ended_at,
                    finished_at=EXCLUDED.finished_at,revision=EXCLUDED.revision,updated_at=EXCLUDED.updated_at
                WHERE reading_runs.user_id=EXCLUDED.user_id
                """, r.id(), user, r.bookId(), r.ordinal(), r.status().name(), r.origin(), ts(r.startedAt()),
                ts(r.endedAt()), ts(r.finishedAt()), r.revision(), ts(r.createdAt()), ts(r.updatedAt()));
    }
    public void deleteReading(UUID user, UUID id) { jdbc.update("DELETE FROM reading_runs WHERE user_id=? AND id=?", user, id); }
    public Optional<Progress> progress(UUID user, UUID run) {
        return one("SELECT * FROM reading_progress WHERE user_id=? AND run_id=?", this::progressRow, user, run);
    }
    public void saveProgress(UUID user, Progress p) {
        jdbc.update("""
                INSERT INTO reading_progress(run_id,user_id,book_id,locator,percent,revision,updated_at,client_recorded_at)
                VALUES (?,?,?,?::jsonb,?,?,?,?) ON CONFLICT(run_id) DO UPDATE SET locator=EXCLUDED.locator,
                    percent=EXCLUDED.percent,revision=EXCLUDED.revision,updated_at=EXCLUDED.updated_at,
                    client_recorded_at=EXCLUDED.client_recorded_at WHERE reading_progress.user_id=EXCLUDED.user_id
                """, p.runId(), user, p.bookId(), encode(p.locator()), p.percent(), p.revision(), ts(p.updatedAt()), ts(p.clientRecordedAt()));
    }
    public Optional<Translation> translation(UUID user, UUID id) {
        return one("SELECT * FROM saved_translations WHERE user_id=? AND id=?", this::translationRow, user, id);
    }
    public Optional<Translation> translationByFingerprint(UUID user, String fingerprint) {
        return one("SELECT * FROM saved_translations WHERE user_id=? AND fingerprint=? AND deleted_at IS NULL", this::translationRow, user, fingerprint);
    }
    public boolean translationIdExists(UUID id) { return exists("saved_translations", id); }
    public void saveTranslation(UUID user, Translation t, String fingerprint) {
        jdbc.update("""
                INSERT INTO saved_translations(id,user_id,book_id,source_book_id,book_snapshot,selected_text,context,
                    translation,explanation,target_language,locator,fingerprint,origin,revision,created_at,updated_at,deleted_at)
                VALUES (?,?,?,?,?::jsonb,?,?,?,?,?,?::jsonb,?,?,?,?,?,?)
                ON CONFLICT(id) DO UPDATE SET book_id=EXCLUDED.book_id,book_snapshot=EXCLUDED.book_snapshot,
                    selected_text=EXCLUDED.selected_text,context=EXCLUDED.context,translation=EXCLUDED.translation,
                    explanation=EXCLUDED.explanation,target_language=EXCLUDED.target_language,locator=EXCLUDED.locator,
                    fingerprint=EXCLUDED.fingerprint,origin=EXCLUDED.origin,revision=EXCLUDED.revision,
                    updated_at=EXCLUDED.updated_at,deleted_at=EXCLUDED.deleted_at
                WHERE saved_translations.user_id=EXCLUDED.user_id
                """, t.id(), user, t.bookId(), t.sourceBookId(), encode(t.bookSnapshot()), t.selectedText(), t.context(),
                t.translation(), t.explanation(), t.targetLanguage(), encode(t.locator()), fingerprint, t.origin(),
                t.revision(), ts(t.createdAt()), ts(t.updatedAt()), ts(t.deletedAt()));
    }
    public List<Translation> translations(UUID user, UUID book, String afterKey, UUID afterId, int limit) {
        var args = new ArrayList<Object>(); args.add(user);
        var sql = new StringBuilder("SELECT * FROM saved_translations WHERE user_id=? AND deleted_at IS NULL");
        if (book != null) { sql.append(" AND book_id=?"); args.add(book); }
        if (afterId != null) { sql.append(" AND (created_at,id) < (?,?)"); args.add(ts(Instant.parse(afterKey))); args.add(afterId); }
        sql.append(" ORDER BY created_at DESC,id DESC LIMIT ?"); args.add(limit);
        return jdbc.query(sql.toString(), this::translationRow, args.toArray());
    }
    public List<Reading> history(UUID user, UUID book, Status status, String afterKey, UUID afterId, int limit) {
        var args = new ArrayList<Object>(); args.add(user); args.add(status.name());
        var sql = new StringBuilder("SELECT * FROM reading_runs WHERE user_id=? AND status=?");
        if (book != null) { sql.append(" AND book_id=?"); args.add(book); }
        if (afterId != null) { sql.append(" AND (COALESCE(finished_at,ended_at,started_at),id) < (?,?)"); args.add(ts(Instant.parse(afterKey))); args.add(afterId); }
        sql.append(" ORDER BY COALESCE(finished_at,ended_at,started_at) DESC,id DESC LIMIT ?"); args.add(limit);
        return jdbc.query(sql.toString(), this::readingRow, args.toArray());
    }
    public long translationCount(UUID user, UUID book) {
        return jdbc.queryForObject("SELECT count(*) FROM saved_translations WHERE user_id=? AND book_id=? AND deleted_at IS NULL", Long.class, user, book);
    }
    public Summary summary(UUID user) {
        return jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM library_books WHERE user_id=? AND deleted_at IS NULL),
                  (SELECT count(*) FROM reading_runs WHERE user_id=? AND status='READING'),
                  (SELECT count(DISTINCT book_id) FROM reading_runs WHERE user_id=? AND status='FINISHED'),
                  (SELECT count(*) FROM reading_runs WHERE user_id=? AND status='FINISHED'),
                  (SELECT count(*) FROM saved_translations WHERE user_id=? AND deleted_at IS NULL),
                  COALESCE((SELECT last_sequence FROM library_sync_state WHERE user_id=?),0)
                """, (rs,n) -> new Summary(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getLong(4),rs.getLong(5),rs.getLong(6)),
                user,user,user,user,user,user);
    }
    private Book bookRow(ResultSet r, int n) throws SQLException {
        return new Book(uuid(r,"id"),r.getString("content_sha256"),r.getString("format"),r.getString("title"),r.getString("author"),
                r.getString("edition"),r.getBoolean("is_favorite"),r.getLong("revision"),time(r,"created_at"),time(r,"updated_at"),time(r,"last_opened_at"),time(r,"deleted_at"));
    }
    private Reading readingRow(ResultSet r, int n) throws SQLException {
        return new Reading(uuid(r,"id"),uuid(r,"book_id"),r.getInt("ordinal"),Status.valueOf(r.getString("status")),r.getString("origin"),
                time(r,"started_at"),time(r,"ended_at"),time(r,"finished_at"),r.getLong("revision"),time(r,"created_at"),time(r,"updated_at"));
    }
    private Progress progressRow(ResultSet r, int n) throws SQLException {
        return new Progress(uuid(r,"run_id"),uuid(r,"book_id"),decode(r.getString("locator"),Locator.class),r.getBigDecimal("percent"),
                r.getLong("revision"),time(r,"updated_at"),time(r,"client_recorded_at"));
    }
    private Translation translationRow(ResultSet r, int n) throws SQLException {
        return new Translation(uuid(r,"id"),uuid(r,"book_id"),uuid(r,"source_book_id"),decode(r.getString("book_snapshot"),BookSnapshot.class),
                r.getString("selected_text"),r.getString("context"),r.getString("translation"),r.getString("explanation"),r.getString("target_language"),
                decode(r.getString("locator"),Locator.class),r.getString("origin"),r.getLong("revision"),time(r,"created_at"),time(r,"updated_at"),time(r,"deleted_at"));
    }
    private boolean exists(String table, UUID id) { // table is an internal constant, never request input
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM " + table + " WHERE id=?)", Boolean.class, id));
    }
    private <T> Optional<T> one(String sql, RowMapper<T> mapper, Object... args) { return jdbc.query(sql,mapper,args).stream().findFirst(); }
    private static UUID uuid(ResultSet r, String field) throws SQLException { return r.getObject(field,UUID.class); }
    private static Instant time(ResultSet r, String field) throws SQLException { var t=r.getTimestamp(field); return t==null?null:t.toInstant(); }
    static Timestamp ts(Instant value) { return value==null?null:Timestamp.from(value); }
    String encode(Object value) {
        if (value==null) return null;
        try { return json.writeValueAsString(value); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    private <T> T decode(String value, Class<T> type) {
        if (value==null) return null;
        try { return json.readValue(value,type); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
