package com.aireader.application.port;

import com.aireader.domain.library.LibraryModels.*;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface LibraryRepository {
    Optional<Book> book(UUID user, UUID id);
    Optional<Book> bookByHash(UUID user, String hash);
    boolean bookIdExists(UUID id);
    void saveBook(UUID user, Book book);
    List<Book> books(UUID user, String status, Boolean favorite, String sort, String afterKey, UUID afterId, int limit);
    Optional<Reading> reading(UUID user, UUID id);
    Optional<Reading> currentReading(UUID user, UUID book);
    List<Reading> readings(UUID user, UUID book);
    boolean readingIdExists(UUID id);
    int nextOrdinal(UUID user, UUID book);
    void saveReading(UUID user, Reading reading);
    void deleteReading(UUID user, UUID id);
    Optional<Progress> progress(UUID user, UUID run);
    void saveProgress(UUID user, Progress progress);
    Optional<Translation> translation(UUID user, UUID id);
    Optional<Translation> translationByFingerprint(UUID user, String fingerprint);
    boolean translationIdExists(UUID id);
    void saveTranslation(UUID user, Translation translation, String fingerprint);
    List<Translation> translations(UUID user, UUID book, String afterKey, UUID afterId, int limit);
    List<Reading> history(UUID user, UUID book, Status status, String afterKey, UUID afterId, int limit);
    long translationCount(UUID user, UUID book);
    Summary summary(UUID user);
}
