package com.aireader.api;

import com.aireader.application.port.LibraryTransactions.Reply;
import com.aireader.application.service.LibraryService;
import com.aireader.domain.ReaderPrincipal;
import com.aireader.domain.library.LibraryModels.*;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class LibraryController {
    private final LibraryService library;
    public LibraryController(LibraryService library) { this.library=library; }

    @PostMapping("/library/books")
    @Operation(tags="Книги", summary="Добавить книгу по метаданным и SHA-256 файла")
    ResponseEntity<?> create(@AuthenticationPrincipal ReaderPrincipal p,@RequestBody CreateBook body,HttpServletRequest request) {
        return reply(library.createBook(p,key(request),body));
    }
    @GetMapping("/library/books")
    @Operation(tags="Книги", summary="Библиотека с фильтрами и курсорной пагинацией")
    Page<BookView> books(@AuthenticationPrincipal ReaderPrincipal p,@RequestParam(required=false) String status,
            @RequestParam(required=false) Boolean favorite,@RequestParam(defaultValue="recent") String sort,
            @RequestParam(defaultValue="30") int limit,@RequestParam(required=false) String cursor) {
        return library.books(p,status,favorite,sort,limit,cursor);
    }
    @GetMapping("/library/books/{bookId}")
    @Operation(tags="Книги", summary="Книга, текущее прочтение и прогресс")
    ResponseEntity<BookView> book(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID bookId) {
        BookView result=library.book(p,bookId); return ResponseEntity.ok().eTag("\""+result.book().revision()+"\"").body(result);
    }
    @PatchMapping("/library/books/{bookId}")
    @Operation(tags="Книги", summary="Изменить метаданные или признак избранной книги")
    ResponseEntity<?> update(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID bookId,@RequestBody UpdateBook body,HttpServletRequest r) {
        return reply(library.updateBook(p,bookId,key(r),match(r),body));
    }
    @PostMapping("/library/books/{bookId}/open")
    @Operation(tags="Чтение и прогресс", summary="Открыть книгу; при первом открытии создать прочтение")
    ResponseEntity<?> open(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID bookId,HttpServletRequest r) {
        return reply(library.openBook(p,bookId,key(r),match(r)));
    }
    @PostMapping("/library/books/{bookId}/reading-runs")
    @Operation(tags="Чтение и прогресс", summary="Начать новое прочтение, сохранив прежнюю историю")
    ResponseEntity<?> start(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID bookId,@RequestBody ReadingStart body,HttpServletRequest r) {
        return reply(library.startReading(p,bookId,body.runId(),key(r),match(r)));
    }
    @PatchMapping("/library/reading-runs/{runId}")
    @Operation(tags="Чтение и прогресс", summary="Завершить, прекратить или возобновить последнее прочтение")
    ResponseEntity<?> change(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID runId,@RequestBody ReadingChange body,HttpServletRequest r) {
        return reply(library.changeReading(p,runId,body.status(),key(r),match(r)));
    }
    @GetMapping("/library/reading-runs/{runId}/progress")
    @Operation(tags="Чтение и прогресс", summary="Получить сохранённое место чтения")
    ResponseEntity<Progress> progress(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID runId) {
        Progress result=library.progress(p,runId); return ResponseEntity.ok().eTag("\""+result.revision()+"\"").body(result);
    }
    @PutMapping("/library/reading-runs/{runId}/progress")
    @Operation(tags="Чтение и прогресс", summary="Сохранить EPUB_CFI и процент; устаревшая ревизия даёт 412")
    ResponseEntity<?> progress(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID runId,@RequestBody SaveProgress body,HttpServletRequest r) {
        return reply(library.saveProgress(p,runId,key(r),match(r),body));
    }
    @PostMapping("/library/books/{bookId}/import-reading")
    @Operation(tags="Чтение и прогресс", summary="Импортировать явно выбранное гостевое прочтение")
    ResponseEntity<?> importReading(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID bookId,@RequestBody ImportReading body,HttpServletRequest r) {
        return reply(library.importReading(p,bookId,key(r),match(r),body));
    }
    @GetMapping("/me/reading-history")
    @Operation(tags="История и статистика чтения", summary="История прочтений; по умолчанию только завершённые")
    Page<Reading> history(@AuthenticationPrincipal ReaderPrincipal p,@RequestParam(required=false) UUID bookId,
            @RequestParam(defaultValue="FINISHED") Status status,@RequestParam(defaultValue="30") int limit,@RequestParam(required=false) String cursor) {
        return library.history(p,bookId,status,limit,cursor);
    }
    @GetMapping("/me/reading-summary")
    @Operation(tags="История и статистика чтения", summary="Сводка чтения и общего избранного пользователя")
    Summary summary(@AuthenticationPrincipal ReaderPrincipal p) { return library.summary(p); }
    @PostMapping("/me/saved-translations")
    @Operation(tags="Сохранённые переводы", summary="Сохранить понравившийся перевод независимо от AI-кэша")
    ResponseEntity<?> save(@AuthenticationPrincipal ReaderPrincipal p,@RequestBody SaveTranslation body,HttpServletRequest r) {
        return reply(library.saveTranslation(p,key(r),body,false));
    }
    @PostMapping("/me/saved-translations/import")
    @Operation(tags="Сохранённые переводы", summary="Перенести сохранённый перевод из гостевого раздела")
    ResponseEntity<?> importTranslation(@AuthenticationPrincipal ReaderPrincipal p,@RequestBody SaveTranslation body,HttpServletRequest r) {
        return reply(library.saveTranslation(p,key(r),body,true));
    }
    @GetMapping("/me/saved-translations")
    @Operation(tags="Сохранённые переводы", summary="Общее избранное; bookId ограничивает список одной книгой")
    Page<Translation> translations(@AuthenticationPrincipal ReaderPrincipal p,@RequestParam(required=false) UUID bookId,
            @RequestParam(defaultValue="30") int limit,@RequestParam(required=false) String cursor) {
        return library.translations(p,bookId,limit,cursor);
    }
    @DeleteMapping("/me/saved-translations/{id}")
    @Operation(tags="Сохранённые переводы", summary="Снять лайк перевода")
    ResponseEntity<?> deleteTranslation(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID id,HttpServletRequest r) {
        return reply(library.deleteTranslation(p,id,key(r),match(r)));
    }
    @DeleteMapping("/library/books/{bookId}")
    @Operation(tags="Книги", summary="Удалить книгу и историю; сохранить отвязанные переводы")
    ResponseEntity<?> deleteBook(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID bookId,HttpServletRequest r) {
        return reply(library.deleteBook(p,bookId,key(r),match(r)));
    }
    @PostMapping("/library/books/{bookId}/restore")
    @Operation(tags="Книги", summary="Явно восстановить книгу без удалённой истории")
    ResponseEntity<?> restore(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID bookId,@RequestBody UpdateBook body,HttpServletRequest r) {
        return reply(library.restoreBook(p,bookId,key(r),match(r),body));
    }
    @PostMapping("/library/sync-snapshots")
    @Operation(tags="Синхронизация библиотеки", summary="Создать согласованный полный снимок на 15 минут")
    ResponseEntity<?> snapshot(@AuthenticationPrincipal ReaderPrincipal p,HttpServletRequest r) { return reply(library.snapshot(p,key(r))); }
    @GetMapping("/library/sync-snapshots/{id}")
    @Operation(tags="Синхронизация библиотеки", summary="Следующая страница полного снимка")
    Object snapshotPage(@AuthenticationPrincipal ReaderPrincipal p,@PathVariable UUID id,@RequestParam(required=false) String cursor,
            @RequestParam(defaultValue="200") int limit) { return library.snapshotPage(p,id,cursor,limit); }
    @GetMapping("/library/changes")
    @Operation(tags="Синхронизация библиотеки", summary="Изменения после курсора, включая удаления; журнал хранится 30 дней")
    Object changes(@AuthenticationPrincipal ReaderPrincipal p,@RequestParam(required=false) String cursor,
            @RequestParam(defaultValue="200") int limit) { return library.changes(p,cursor,limit); }

    private static String key(HttpServletRequest r) { return r.getHeader("Idempotency-Key"); }
    private static String match(HttpServletRequest r) { return r.getHeader("If-Match"); }
    private static ResponseEntity<?> reply(Reply reply) { return ResponseEntity.status(reply.status()).body(reply.body()); }
    public record ReadingStart(UUID runId) { }
    public record ReadingChange(Status status) { }
}
