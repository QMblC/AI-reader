package com.aireader.domain.library;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Persistent reader data; device files and temporary AI cache are separate. */
public final class LibraryModels {
    private LibraryModels() { }
    public enum Status { READING, FINISHED, ABANDONED }
    public record Position(String scheme, String value) { }
    public record Locator(int schemaVersion, String type, String contentHash, String href,
                          Position position, String quote) { }
    public record Book(UUID id, String contentSha256, String format, String title, String author,
                       String edition, boolean isFavorite, long revision, Instant createdAt,
                       Instant updatedAt, Instant lastOpenedAt, Instant deletedAt) { }
    public record Reading(UUID id, UUID bookId, int ordinal, Status status, String origin,
                          Instant startedAt, Instant endedAt, Instant finishedAt, long revision,
                          Instant createdAt, Instant updatedAt) { }
    public record Progress(UUID runId, UUID bookId, Locator locator, BigDecimal percent, long revision,
                           Instant updatedAt, Instant clientRecordedAt) { }
    public record BookSnapshot(String title, String author, String edition, String contentSha256) { }
    public record Translation(UUID id, UUID bookId, UUID sourceBookId, BookSnapshot bookSnapshot,
                              String selectedText, String context, String translation, String explanation,
                              String targetLanguage, Locator locator, String origin, long revision,
                              Instant createdAt, Instant updatedAt, Instant deletedAt) { }
    public record BookView(Book book, String status, Reading reading, Progress progress, long savedTranslationsCount) { }
    public record Page<T>(List<T> items, String nextCursor) { }
    public record Summary(long libraryBooks, long readingBooks, long finishedBooks, long finishedReadings,
                          long savedTranslations, long asOfSequence) { }
    public record CreateBook(UUID id, String contentSha256, String format, String title, String author, String edition) { }
    public record UpdateBook(String title, String author, String edition, Boolean isFavorite) { }
    public record SaveProgress(Locator locator, BigDecimal percent, Instant clientRecordedAt) { }
    public record SaveTranslation(UUID id, UUID bookId, String selectedText, String context, String translation,
                                  String explanation, String targetLanguage, Locator locator, BookSnapshot sourceMetadata) { }
    public record ImportReading(UUID runId, Status status, Instant startedAt, Instant endedAt,
                                Locator locator, BigDecimal percent) { }
}
