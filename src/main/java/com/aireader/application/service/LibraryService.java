package com.aireader.application.service;

import com.aireader.application.port.LibraryException;
import com.aireader.application.port.LibraryRepository;
import com.aireader.application.port.LibraryTransactions;
import com.aireader.application.port.LibraryTransactions.Change;
import com.aireader.application.port.LibraryTransactions.Reply;
import com.aireader.domain.ReaderPrincipal;
import com.aireader.domain.library.LibraryModels.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class LibraryService {
    private final LibraryRepository repo;
    private final LibraryTransactions transactions;
    private final Clock clock;
    private final ObjectMapper json;
    public LibraryService(LibraryRepository repo, LibraryTransactions transactions, Clock clock, ObjectMapper json) {
        this.repo=repo; this.transactions=transactions; this.clock=clock; this.json=json;
    }
    public Reply createBook(ReaderPrincipal p,String key,CreateBook request) {
        return command(p,key,"POST/books",null,request,()-> {
            requiredId(request.id()); validateBook(request.contentSha256(),request.format(),request.title(),request.author(),request.edition());
            var byId=repo.book(p.userId(),request.id());
            if (byId.isPresent() && !byId.get().contentSha256().equals(request.contentSha256())) fail(409,"BOOK_ID_CONFLICT");
            var existing=repo.bookByHash(p.userId(),request.contentSha256());
            if (existing.isPresent()) {
                if (existing.get().deletedAt()!=null) throw new LibraryException(410,"BOOK_DELETED",existing.get());
                return ok(view(p.userId(),existing.get()));
            }
            if (repo.bookIdExists(request.id())) fail(409,"BOOK_ID_CONFLICT");
            Book b=new Book(request.id(),request.contentSha256(),request.format(),request.title(),request.author(),request.edition(),false,1,now(),now(),null,null);
            saveBook(p.userId(),b); return new Reply(201,view(p.userId(),b));
        });
    }
    public BookView book(ReaderPrincipal p,UUID id) {
        return transactions.read(p,()->view(p.userId(),activeBook(p.userId(),id)));
    }
    public Reply updateBook(ReaderPrincipal p,UUID id,String key,String match,UpdateBook request) {
        return command(p,key,"PATCH/books/"+id,match,request,()-> {
            Book b=activeBook(p.userId(),id); revision(match,b.revision(),b);
            if (request.title()!=null) text(request.title(),500,true);
            text(request.author(),300,false); text(request.edition(),300,false);
            Book updated=new Book(b.id(),b.contentSha256(),b.format(),value(request.title(),b.title()),value(request.author(),b.author()),
                    value(request.edition(),b.edition()),request.isFavorite()==null?b.isFavorite():request.isFavorite(),b.revision()+1,b.createdAt(),now(),b.lastOpenedAt(),null);
            saveBook(p.userId(),updated); return ok(view(p.userId(),updated));
        });
    }
    public Reply restoreBook(ReaderPrincipal p,UUID id,String key,String match,UpdateBook request) {
        return command(p,key,"POST/books/"+id+"/restore",match,request,()-> {
            Book b=ownedBook(p.userId(),id); revision(match,b.revision(),b);
            if (b.deletedAt()==null) fail(409,"BOOK_NOT_DELETED");
            text(request.title(),500,true); text(request.author(),300,false); text(request.edition(),300,false);
            Book restored=new Book(b.id(),b.contentSha256(),b.format(),request.title(),request.author(),request.edition(),
                    Boolean.TRUE.equals(request.isFavorite()),b.revision()+1,b.createdAt(),now(),null,null);
            saveBook(p.userId(),restored); return ok(view(p.userId(),restored));
        });
    }
    public Reply openBook(ReaderPrincipal p,UUID id,String key,String match) {
        return command(p,key,"POST/books/"+id+"/open",match,null,()-> {
            Book b=activeBook(p.userId(),id); revision(match,b.revision(),b);
            Book opened=touch(b); saveBook(p.userId(),opened);
            if (repo.currentReading(p.userId(),id).isEmpty()) createReading(p.userId(),opened,UUID.randomUUID(),Status.READING,"SERVER",now(),null,null,BigDecimal.ZERO);
            return ok(view(p.userId(),opened));
        });
    }
    public Reply startReading(ReaderPrincipal p,UUID bookId,UUID runId,String key,String match) {
        return command(p,key,"POST/books/"+bookId+"/reading-runs",match,runId,()-> {
            requiredId(runId); Book b=activeBook(p.userId(),bookId); revision(match,b.revision(),b);
            ensureNoOpen(p.userId(),bookId);
            Reading r=createReading(p.userId(),b,runId,Status.READING,"SERVER",now(),null,null,BigDecimal.ZERO);
            Book touched=touch(b); saveBook(p.userId(),touched);
            return new Reply(201,new ReadingReply(r,repo.progress(p.userId(),r.id()).orElseThrow(),view(p.userId(),touched)));
        });
    }
    public Reply changeReading(ReaderPrincipal p,UUID id,Status target,String key,String match) {
        return command(p,key,"PATCH/reading-runs/"+id,match,target,()-> {
            if (target==null) fail(400,"VALIDATION_FAILED");
            Reading r=ownedReading(p.userId(),id); revision(match,r.revision(),r);
            Book b=activeBook(p.userId(),r.bookId());
            if (r.status()==target) fail(409,"READING_STATE_CONFLICT");
            if (target==Status.READING) {
                var latest=repo.currentReading(p.userId(),r.bookId()).orElseThrow();
                if (!latest.id().equals(id)) fail(409,"READING_STATE_CONFLICT");
                ensureNoOpen(p.userId(),r.bookId());
            } else if (r.status()!=Status.READING) fail(409,"READING_STATE_CONFLICT");
            Instant ended=target==Status.READING?null:now();
            Reading changed=new Reading(r.id(),r.bookId(),r.ordinal(),target,r.origin(),r.startedAt(),ended,target==Status.FINISHED?ended:null,
                    r.revision()+1,r.createdAt(),now());
            repo.saveReading(p.userId(),changed); publish(p.userId(),"READING",id,changed.revision(),changed,false);
            Book updated=touch(b); saveBook(p.userId(),updated);
            return ok(new ReadingReply(changed,repo.progress(p.userId(),id).orElseThrow(),view(p.userId(),updated)));
        });
    }
    public Progress progress(ReaderPrincipal p,UUID id) {
        return transactions.read(p,()-> { ownedReading(p.userId(),id); return repo.progress(p.userId(),id).orElseThrow(); });
    }
    public Reply saveProgress(ReaderPrincipal p,UUID id,String key,String match,SaveProgress request) {
        return command(p,key,"PUT/reading-runs/"+id+"/progress",match,request,()-> {
            Reading r=ownedReading(p.userId(),id); Progress previous=repo.progress(p.userId(),id).orElseThrow();
            revision(match,previous.revision(),previous);
            if (r.status()!=Status.READING) fail(409,"READING_CLOSED");
            Book b=activeBook(p.userId(),r.bookId()); validateLocator(request.locator(),b,true); percent(request.percent());
            if (request.clientRecordedAt()!=null && (request.clientRecordedAt().isBefore(Instant.EPOCH)
                    || request.clientRecordedAt().isAfter(Instant.parse("9999-12-31T23:59:59Z")))) fail(400,"VALIDATION_FAILED");
            Progress updated=new Progress(id,r.bookId(),request.locator(),request.percent(),previous.revision()+1,now(),request.clientRecordedAt());
            repo.saveProgress(p.userId(),updated);
            long sequence=publish(p.userId(),"PROGRESS",id,updated.revision(),updated,false);
            return ok(new ProgressReply(updated,sequence));
        });
    }
    public Reply importReading(ReaderPrincipal p,UUID bookId,String key,String match,ImportReading request) {
        return command(p,key,"POST/books/"+bookId+"/import-reading",match,request,()-> {
            requiredId(request.runId()); Book b=activeBook(p.userId(),bookId); revision(match,b.revision(),b);
            if (request.status()==null || request.startedAt()==null) fail(400,"VALIDATION_FAILED");
            Instant started=importTime(request.startedAt()); Instant ended=request.endedAt()==null?null:importTime(request.endedAt());
            if ((request.status()==Status.READING && ended!=null) || (request.status()!=Status.READING && ended==null) || (ended!=null && ended.isBefore(started))) fail(400,"READING_DATES_INVALID");
            if (request.status()==Status.READING) ensureNoOpen(p.userId(),bookId);
            validateLocator(request.locator(),b,false); percent(request.percent());
            Reading r=createReading(p.userId(),b,request.runId(),request.status(),"GUEST_IMPORT",started,ended,request.locator(),request.percent());
            Book updated=touch(b); saveBook(p.userId(),updated);
            return new Reply(201,new ReadingReply(r,repo.progress(p.userId(),r.id()).orElseThrow(),view(p.userId(),updated)));
        });
    }
    public Reply saveTranslation(ReaderPrincipal p,String key,SaveTranslation request,boolean imported) {
        return command(p,key,imported?"POST/saved-translations/import":"POST/saved-translations",null,request,()-> {
            requiredId(request.id());
            text(request.selectedText(),2000,true); text(request.context(),12000,true);
            text(request.translation(),12000,true); text(request.explanation(),24000,true);
            if (!"ru".equals(request.targetLanguage())) fail(400,"VALIDATION_FAILED");
            Book b=request.bookId()==null?null:activeBook(p.userId(),request.bookId());
            if (b==null && request.locator()!=null) fail(400,"LOCATOR_INVALID");
            if (b!=null) validateLocator(request.locator(),b,false);
            BookSnapshot snapshot=b==null?request.sourceMetadata():new BookSnapshot(b.title(),b.author(),b.edition(),b.contentSha256());
            if (snapshot!=null) {
                text(snapshot.title(),500,false); text(snapshot.author(),300,false); text(snapshot.edition(),300,false);
                if (snapshot.contentSha256()!=null && !snapshot.contentSha256().matches("[0-9a-f]{64}")) fail(400,"VALIDATION_FAILED");
            }
            String fingerprint=translationFingerprint(request.bookId(),request.selectedText(),request.context(),request.translation(),request.explanation(),request.targetLanguage());
            var byId=repo.translation(p.userId(),request.id());
            if (byId.isPresent()) {
                Translation old=byId.get();
                if (old.deletedAt()!=null) fail(410,"ENTITY_DELETED");
                String oldFingerprint=translationFingerprint(old.sourceBookId(),old.selectedText(),old.context(),old.translation(),old.explanation(),old.targetLanguage());
                if (!oldFingerprint.equals(fingerprint)) fail(409,"SAVED_TRANSLATION_ID_CONFLICT");
                return ok(old);
            }
            var duplicate=repo.translationByFingerprint(p.userId(),fingerprint);
            if (duplicate.isPresent()) return ok(duplicate.get());
            if (repo.translationIdExists(request.id())) fail(409,"SAVED_TRANSLATION_ID_CONFLICT");
            Translation t=new Translation(request.id(),request.bookId(),request.bookId(),snapshot,request.selectedText(),request.context(),request.translation(),
                    request.explanation(),request.targetLanguage(),request.locator(),imported?"GUEST_IMPORT":"CLIENT_SNAPSHOT",1,now(),now(),null);
            repo.saveTranslation(p.userId(),t,fingerprint); publish(p.userId(),"TRANSLATION",t.id(),t.revision(),t,false);
            return new Reply(201,t);
        });
    }
    public Reply deleteTranslation(ReaderPrincipal p,UUID id,String key,String match) {
        return command(p,key,"DELETE/saved-translations/"+id,match,null,()-> {
            Translation t=repo.translation(p.userId(),id).orElseThrow(()->new LibraryException(404,"RESOURCE_NOT_FOUND"));
            if (t.deletedAt()!=null) fail(410,"ENTITY_DELETED");
            revision(match,t.revision(),t);
            Translation deleted=new Translation(id,null,null,null,null,null,null,null,null,null,null,t.revision()+1,t.createdAt(),now(),now());
            repo.saveTranslation(p.userId(),deleted,null); publish(p.userId(),"TRANSLATION",id,deleted.revision(),null,true);
            return new Reply(204,null);
        });
    }
    public Reply deleteBook(ReaderPrincipal p,UUID id,String key,String match) {
        return command(p,key,"DELETE/books/"+id,match,null,()-> {
            Book b=activeBook(p.userId(),id); revision(match,b.revision(),b);
            for (Reading r:repo.readings(p.userId(),id)) {
                var progress=repo.progress(p.userId(),r.id());
                if (progress.isPresent()) publish(p.userId(),"PROGRESS",r.id(),progress.get().revision()+1,null,true);
                publish(p.userId(),"READING",r.id(),r.revision()+1,null,true); repo.deleteReading(p.userId(),r.id());
            }
            // Page with immutable creation keys while each row is detached from the filter.
            while (true) {
                var translations=repo.translations(p.userId(),id,null,null,200);
                if (translations.isEmpty()) break;
                for (Translation t:translations) {
                    Translation detached=new Translation(t.id(),null,t.sourceBookId(),t.bookSnapshot(),t.selectedText(),t.context(),t.translation(),t.explanation(),
                            t.targetLanguage(),null,t.origin(),t.revision()+1,t.createdAt(),now(),null);
                    String fp=translationFingerprint(t.sourceBookId(),t.selectedText(),t.context(),t.translation(),t.explanation(),t.targetLanguage());
                    repo.saveTranslation(p.userId(),detached,fp); publish(p.userId(),"TRANSLATION",t.id(),detached.revision(),detached,false);
                }
            }
            Book deleted=new Book(id,b.contentSha256(),b.format(),null,null,null,false,b.revision()+1,b.createdAt(),now(),null,now());
            repo.saveBook(p.userId(),deleted); publish(p.userId(),"BOOK",id,deleted.revision(),null,true);
            return new Reply(204,null);
        });
    }
    public Page<BookView> books(ReaderPrincipal p,String status,Boolean favorite,String sort,int limit,String cursor) {
        return transactions.read(p,()-> {
            pageSize(limit,100);
            if (status!=null && !List.of("NOT_STARTED","READING","FINISHED","ABANDONED").contains(status)) fail(400,"INVALID_PARAMETER");
            if (!List.of("recent","title").contains(sort)) fail(400,"INVALID_PARAMETER");
            String scope="books/"+status+"/"+favorite+"/"+sort;
            Cursor c=cursor(p.userId(),scope,cursor);
            var rows=repo.books(p.userId(),status,favorite,sort,c.key(),c.id(),limit+1);
            var items=rows.stream().limit(limit).map(b->view(p.userId(),b)).toList();
            String next=null;
            if (rows.size()>limit) {
                Book last=rows.get(limit-1);
                String sortKey="title".equals(sort)?last.title():(last.lastOpenedAt()==null?Instant.EPOCH:last.lastOpenedAt()).toString();
                next=cursor(p.userId(),scope,sortKey,last.id());
            }
            return new Page<>(items,next);
        });
    }
    public Page<Translation> translations(ReaderPrincipal p,UUID bookId,int limit,String cursor) {
        return transactions.read(p,()-> {
            pageSize(limit,100); if (bookId!=null) activeBook(p.userId(),bookId);
            String scope="translations/"+bookId; Cursor c=cursor(p.userId(),scope,cursor);
            var rows=repo.translations(p.userId(),bookId,c.key(),c.id(),limit+1);
            String next=rows.size()>limit?cursor(p.userId(),scope,rows.get(limit-1).createdAt().toString(),rows.get(limit-1).id()):null;
            return new Page<>(rows.stream().limit(limit).toList(),next);
        });
    }
    public Page<Reading> history(ReaderPrincipal p,UUID bookId,Status status,int limit,String cursor) {
        return transactions.read(p,()-> {
            pageSize(limit,100); if (bookId!=null) activeBook(p.userId(),bookId);
            String scope="history/"+bookId+"/"+status; Cursor c=cursor(p.userId(),scope,cursor);
            var rows=repo.history(p.userId(),bookId,status,c.key(),c.id(),limit+1);
            String next=null;
            if (rows.size()>limit) { var last=rows.get(limit-1); next=cursor(p.userId(),scope,historyTime(last).toString(),last.id()); }
            return new Page<>(rows.stream().limit(limit).toList(),next);
        });
    }
    public Summary summary(ReaderPrincipal p) { return transactions.read(p,()->repo.summary(p.userId())); }
    public Reply snapshot(ReaderPrincipal p,String key) {
        return command(p,key,"POST/sync-snapshots",null,null,()-> {
            int cap=transactions.snapshotEntityLimit(); var entities=new ArrayList<Change>();
            var books=repo.books(p.userId(),null,null,"title",null,null,cap+1);
            for (Book b:books) {
                entities.add(entity("BOOK",b.id(),b.revision(),b));
                for (Reading r:repo.readings(p.userId(),b.id())) {
                    entities.add(entity("READING",r.id(),r.revision(),r));
                    repo.progress(p.userId(),r.id()).ifPresent(progress->entities.add(entity("PROGRESS",r.id(),progress.revision(),progress)));
                }
                snapshotLimit(entities,cap);
            }
            for (Translation t:repo.translations(p.userId(),null,null,null,cap+1)) entities.add(entity("TRANSLATION",t.id(),t.revision(),t));
            entities.addAll(transactions.tombstones(p.userId(),cap+1)); snapshotLimit(entities,cap);
            return ok(transactions.createSnapshot(p.userId(),entities));
        });
    }
    public Object snapshotPage(ReaderPrincipal p,UUID id,String cursor,int limit) {
        return transactions.read(p,()-> { pageSize(limit,200); return transactions.snapshotPage(p.userId(),id,cursor,limit); });
    }
    public Object changes(ReaderPrincipal p,String cursor,int limit) {
        return transactions.read(p,()-> { pageSize(limit,200); return transactions.changes(p.userId(),cursor,limit); });
    }
    private Reading createReading(UUID user,Book b,UUID id,Status status,String origin,Instant started,Instant ended,Locator locator,BigDecimal percent) {
        if (transactions.wasDeleted(user,"READING",id)) fail(410,"ENTITY_DELETED");
        if (repo.readingIdExists(id)) fail(409,"READING_ID_CONFLICT");
        Reading r=new Reading(id,b.id(),repo.nextOrdinal(user,b.id()),status,origin,started,ended,status==Status.FINISHED?ended:null,1,now(),now());
        Progress progress=new Progress(id,b.id(),locator,percent,1,now(),null);
        repo.saveReading(user,r); publish(user,"READING",id,1,r,false);
        repo.saveProgress(user,progress); publish(user,"PROGRESS",id,1,progress,false);
        return r;
    }
    private Book ownedBook(UUID user,UUID id) { return repo.book(user,id).orElseThrow(()->new LibraryException(404,"RESOURCE_NOT_FOUND")); }
    private Book activeBook(UUID user,UUID id) {
        Book b=ownedBook(user,id); if (b.deletedAt()!=null) throw new LibraryException(410,"ENTITY_DELETED",b); return b;
    }
    private Reading ownedReading(UUID user,UUID id) {
        return repo.reading(user,id).orElseThrow(()->new LibraryException(transactions.wasDeleted(user,"READING",id)?410:404,
                transactions.wasDeleted(user,"READING",id)?"ENTITY_DELETED":"RESOURCE_NOT_FOUND"));
    }
    private BookView view(UUID user,Book b) {
        Reading r=repo.currentReading(user,b.id()).orElse(null);
        return new BookView(b,r==null?"NOT_STARTED":r.status().name(),r,r==null?null:repo.progress(user,r.id()).orElse(null),repo.translationCount(user,b.id()));
    }
    private Book touch(Book b) {
        return new Book(b.id(),b.contentSha256(),b.format(),b.title(),b.author(),b.edition(),b.isFavorite(),b.revision()+1,b.createdAt(),now(),now(),null);
    }
    private void saveBook(UUID user,Book b) { repo.saveBook(user,b); publish(user,"BOOK",b.id(),b.revision(),b,false); }
    private long publish(UUID user,String type,UUID id,long rev,Object payload,boolean deleted) { return transactions.publish(user,type,id,rev,payload,deleted); }
    private void ensureNoOpen(UUID user,UUID book) {
        if (repo.currentReading(user,book).filter(r->r.status()==Status.READING).isPresent()) fail(409,"ACTIVE_READING_EXISTS");
    }
    private Reply command(ReaderPrincipal p,String key,String path,String match,Object body,Supplier<Reply> action) {
        String signature=hash(path,Objects.toString(match,""),canonical(json.valueToTree(body)).toString());
        return transactions.write(p,key,signature,action);
    }
    private JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            ObjectNode sorted=json.createObjectNode(); var names=new ArrayList<String>(); node.fieldNames().forEachRemaining(names::add);
            names.stream().sorted().forEach(name->sorted.set(name,canonical(node.get(name)))); return sorted;
        }
        if (node.isArray()) { var array=json.createArrayNode(); node.forEach(item->array.add(canonical(item))); return array; }
        return node;
    }
    private void revision(String match,long current,Object entity) {
        if (match==null) fail(428,"REVISION_REQUIRED");
        if (!match.matches("\"[1-9][0-9]*\"")) fail(400,"REVISION_INVALID");
        long expected;
        try { expected=Long.parseLong(match.substring(1,match.length()-1)); } catch (NumberFormatException e) { throw new LibraryException(400,"REVISION_INVALID"); }
        if (expected!=current) throw new LibraryException(412,"REVISION_CONFLICT",entity);
    }
    private void validateBook(String hash,String format,String title,String author,String edition) {
        if (hash==null || !hash.matches("[0-9a-f]{64}") || !"EPUB".equals(format)) fail(400,"VALIDATION_FAILED");
        text(title,500,true); text(author,300,false); text(edition,300,false);
    }
    private void validateLocator(Locator l,Book b,boolean required) {
        if (l==null) { if (required) fail(400,"LOCATOR_INVALID"); return; }
        if (l.schemaVersion()!=1 || !"EPUB".equals(l.type()) || !b.contentSha256().equals(l.contentHash())
                || l.href()==null || l.href().isBlank() || l.href().length()>1000 || l.position()==null
                || !"EPUB_CFI".equals(l.position().scheme()) || l.position().value()==null
                || l.position().value().length()>4000 || !l.position().value().startsWith("epubcfi(") || !l.position().value().endsWith(")")
                || l.position().value().length()<=9 || (l.quote()!=null && l.quote().length()>200)
                || json.valueToTree(l).toString().getBytes(StandardCharsets.UTF_8).length>8192) fail(400,"LOCATOR_INVALID");
    }
    private void percent(BigDecimal value) {
        if (value==null || value.compareTo(BigDecimal.ZERO)<0 || value.compareTo(BigDecimal.valueOf(100))>0 || value.stripTrailingZeros().scale()>2) fail(400,"VALIDATION_FAILED");
    }
    private void text(String value,int max,boolean required) {
        if ((required && (value==null || value.isBlank())) || (value!=null && value.length()>max)) fail(400,"VALIDATION_FAILED");
    }
    private Instant importTime(Instant value) { if (value.isBefore(Instant.EPOCH) || value.isAfter(now().plusSeconds(300))) fail(400,"READING_DATES_INVALID"); return value.isAfter(now())?now():value; }
    private void requiredId(UUID id) { if (id==null) fail(400,"VALIDATION_FAILED"); }
    private void pageSize(int size,int max) { if (size<1 || size>max) fail(400,"INVALID_PARAMETER"); }
    private void snapshotLimit(List<?> items,int cap) { if (items.size()>cap) fail(413,"SYNC_SNAPSHOT_TOO_LARGE"); }
    private Change entity(String type,UUID id,long rev,Object payload) { return new Change(0,type,id,rev,"UPSERT",payload); }
    private Instant historyTime(Reading r) { return r.finishedAt()!=null?r.finishedAt():r.endedAt()!=null?r.endedAt():r.startedAt(); }
    private Instant now() { return clock.instant(); }
    private static String value(String replacement,String old) { return replacement==null?old:replacement; }
    private static void fail(int status,String code) { throw new LibraryException(status,code); }
    private Reply ok(Object body) { return new Reply(200,body); }
    private Cursor cursor(UUID user,String scope,String value) {
        if (value==null) return new Cursor(null,null);
        try {
            if (value.length()>4096) fail(400,"INVALID_CURSOR");
            JsonNode c=json.readTree(Base64.getUrlDecoder().decode(value));
            if (c==null || !c.isObject() || !user.toString().equals(c.path("user").asText()) || !scope.equals(c.path("scope").asText()) || !c.path("key").isTextual()) fail(400,"INVALID_CURSOR");
            String sortKey=c.path("key").asText();
            if (!scope.endsWith("/title")) Instant.parse(sortKey);
            return new Cursor(sortKey,UUID.fromString(c.path("id").asText()));
        } catch (LibraryException e) { throw e; } catch (Exception e) { throw new LibraryException(400,"INVALID_CURSOR"); }
    }
    private String cursor(UUID user,String scope,String sortKey,UUID id) {
        try { return Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(Map.of("user",user,"scope",scope,"key",sortKey,"id",id))); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    public static String translationFingerprint(UUID sourceBook,String selected,String context,String translation,String explanation,String language) {
        return hash("translation-v1",Objects.toString(sourceBook,""),selected,context,translation,explanation,language);
    }
    private static String hash(String... fields) {
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            for (String field:fields) {
                byte[] data=Normalizer.normalize(field.replace("\r\n","\n"),Normalizer.Form.NFC).getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(data.length).array()); digest.update(data);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private record Cursor(String key,UUID id) { }
    public record ReadingReply(Reading reading,Progress progress,BookView book) { }
    public record ProgressReply(Progress progress,long syncSequence) { }
}
