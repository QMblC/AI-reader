package com.aireader.infrastructure.security;

import com.aireader.application.port.IdentityProvider;
import com.aireader.application.port.LibraryException;
import com.aireader.application.service.LibraryService;
import com.aireader.domain.ReaderPrincipal;
import com.aireader.domain.library.LibraryModels.*;
import com.aireader.infrastructure.storage.library.PostgresLibraryTransactions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named="AI_READER_POSTGRES_TEST_URL",matches=".+")
@SpringBootTest(properties={
        "app.mobile-access.firebase-project-number=1234","app.mobile-access.firebase-app-ids=1:1234:android:ab,1:1234:ios:cd",
        "app.accounts.enabled=true","app.accounts.firebase-project-id=demo-project",
        "app.accounts.reply-encryption-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "app.accounts.requests-per-minute=10000","app.accounts.maintenance-interval=1h","cache.cleanup-interval=1h",
        "app.library.enabled=true","app.library.requests-per-minute=10000","app.library.maintenance-interval=1h",
        "yandex.enabled=false","illustration.enabled=false"
})
@AutoConfigureMockMvc
@Import(MobileAccessIntegrationTest.LocalAppCheck.class)
class LibraryIntegrationTest {
    private static final Instant NOW=Instant.parse("2026-11-11T10:00:30Z");
    private static final String APP="1:1234:android:ab";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired RSAKey signingKey;
    @Autowired AccountSessions accounts;
    @Autowired AccountMaintenance accountMaintenance;
    @Autowired LibraryService library;
    @Autowired PostgresLibraryTransactions sync;
    @Autowired PlatformTransactionManager transactions;
    @MockitoBean IdentityProvider identities;
    private String appCheck;
    private AccountSessions.LoginReply alice;
    private AccountSessions.LoginReply bob;

    @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",()->System.getenv("AI_READER_POSTGRES_TEST_URL"));
        r.add("spring.datasource.username",()->System.getenv("AI_READER_POSTGRES_TEST_USERNAME"));
        r.add("spring.datasource.password",()->System.getenv("AI_READER_POSTGRES_TEST_PASSWORD"));
    }
    @BeforeEach void setup() throws Exception {
        jdbc.execute("TRUNCATE users,guest_sessions,guest_access_tokens,deleted_identities,api_usage,analysis_cache,illustration_jobs CASCADE");
        for (String name:List.of("alice","bob")) when(identities.verify(name)).thenReturn(new IdentityProvider.Identity(
                "https://securetoken.google.com/demo-project",name,name+"@example.com",false,NOW));
        var jwt=new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).build(),new JWTClaimsSet.Builder()
                .issuer("https://firebaseappcheck.googleapis.com/1234").audience("projects/1234").subject(APP).expirationTime(Date.from(NOW.plusSeconds(300))).build());
        jwt.sign(new RSASSASigner(signingKey)); appCheck=jwt.serialize();
        alice=accounts.login(APP,"alice","phone",key()); bob=accounts.login(APP,"bob","phone",key());
    }

    @Test void readsBackwardsFinishesRereadsAndCountsDistinctBooks() throws Exception {
        JsonNode book=create(alice,hash('a'),"A book"); String id=book.path("book").path("id").asText();
        book=body(send(command(post(books()+"/"+id+"/open"),null,1),alice).andExpect(status().isOk()));
        String run=book.path("reading").path("id").asText();
        JsonNode position=body(send(command(put(progress(run)),position(hash('a'),70),1),alice).andExpect(status().isOk()));
        assertThat(position.path("progress").path("revision").asLong()).isEqualTo(2);
        send(command(put(progress(run)),position(hash('a'),20),2),alice).andExpect(status().isOk()).andExpect(jsonPath("$.progress.percent").value(20));
        send(command(patch(runs()+"/"+run),Map.of("status","FINISHED"),1),alice).andExpect(status().isOk());
        send(get("/api/v1/me/reading-history"),alice).andExpect(jsonPath("$.items.length()").value(1));
        send(command(put(progress(run)),position(hash('a'),50),3),alice).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("READING_CLOSED"));
        JsonNode opened=body(send(command(post(books()+"/"+id+"/open"),null,3),alice).andExpect(status().isOk()));
        assertThat(opened.path("reading").path("id").asText()).isEqualTo(run);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reading_runs",Integer.class)).isEqualTo(1);
        UUID second=UUID.randomUUID();
        send(command(post(books()+"/"+id+"/reading-runs"),Map.of("runId",second),4),alice).andExpect(status().isCreated());
        send(command(patch(runs()+"/"+second),Map.of("status","FINISHED"),1),alice).andExpect(status().isOk());
        send(get("/api/v1/me/reading-summary"),alice).andExpect(jsonPath("$.finishedBooks").value(1))
                .andExpect(jsonPath("$.finishedReadings").value(2)).andExpect(jsonPath("$.readingBooks").value(0));
        send(get(books()).param("status","FINISHED"),alice).andExpect(jsonPath("$.items.length()").value(1));
    }

    @Test void persistsLikesAcrossCacheCleanupAndSessionsAndFiltersByBook() throws Exception {
        String id=create(alice,hash('a'),"First").path("book").path("id").asText();
        String other=create(alice,hash('b'),"Second").path("book").path("id").asText();
        UUID savedId=UUID.randomUUID(); Map<String,Object> first=translation(savedId,id,"Перевод");
        JsonNode saved=body(send(command(post(saved()),first,null),alice).andExpect(status().isCreated()));
        send(command(post(saved()),translation(UUID.randomUUID(),id,"Перевод"),null),alice).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(savedId.toString()));
        send(command(post(saved()),translation(UUID.randomUUID(),id,"Другой вариант"),null),alice).andExpect(status().isCreated());
        send(command(post(saved()),translation(UUID.randomUUID(),other,"Перевод"),null),alice).andExpect(status().isCreated());
        send(command(post(saved()),translation(UUID.randomUUID(),null,"Без книги"),null),alice).andExpect(status().isCreated());
        jdbc.update("DELETE FROM analysis_cache");
        jdbc.update("UPDATE saved_translations SET created_at=?",Timestamp.from(NOW.minusSeconds(3*86400)));
        var phone=accounts.login(APP,"alice","second device",key());
        send(get(saved()),phone).andExpect(jsonPath("$.items.length()").value(4));
        send(get(saved()).param("bookId",id),phone).andExpect(jsonPath("$.items.length()").value(2));
        send(get(books()+"/"+id),phone).andExpect(jsonPath("$.savedTranslationsCount").value(2));
        assertThat(saved.path("bookSnapshot").path("title").asText()).isEqualTo("First");
        send(command(delete(saved()+"/"+savedId),null,1),phone).andExpect(status().isNoContent());
        send(command(post(saved()),first,null),phone).andExpect(status().isGone());
        send(command(post(saved()),translation(UUID.randomUUID(),id,"Перевод"),null),phone).andExpect(status().isCreated());
    }

    @Test void rejectsStaleRevisionsAndRecoversCommittedRepliesBeforeCheckingIfMatch() throws Exception {
        String id=create(alice,hash('a'),"Book").path("book").path("id").asText(); String operation=key();
        var open=post(books()+"/"+id+"/open");
        JsonNode first=body(send(operation(command(open,null,1),operation),alice).andExpect(status().isOk()));
        JsonNode retry=body(send(post(books()+"/"+id+"/open").header("If-Match","\"1\"").header("Idempotency-Key",operation),alice).andExpect(status().isOk()));
        assertThat(retry).isEqualTo(first);
        send(post(books()+"/"+id+"/open").header("If-Match","\"2\"").header("Idempotency-Key",operation),alice)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        send(command(patch(books()+"/"+id),Map.of("title","Changed"),1),alice).andExpect(status().isPreconditionFailed())
                .andExpect(jsonPath("$.current.revision").value(2));
        send(command(patch(books()+"/"+id),Map.of("title","Changed"),null),alice).andExpect(status().is(428));
        send(post(books()+"/"+id+"/open").header("If-Match","\"2\""),alice).andExpect(status().isBadRequest());
        send(command(patch(books()+"/"+id),Map.of("title","Changed"),2),alice).andExpect(status().isOk());
        String run=first.path("reading").path("id").asText();
        // Metadata and progress use independent revisions.
        send(command(put(progress(run)),position(hash('a'),33),1),alice).andExpect(status().isOk());
        send(command(put(progress(run)),position(hash('a'),35),1),alice).andExpect(status().isPreconditionFailed());
    }

    @Test void enforcesOwnerAtEveryRouteAndAtDatabaseForeignKeys() throws Exception {
        String id=create(alice,hash('a'),"Private").path("book").path("id").asText();
        JsonNode opened=body(send(command(post(books()+"/"+id+"/open"),null,1),alice).andExpect(status().isOk()));
        String run=opened.path("reading").path("id").asText();
        String savedId=body(send(command(post(saved()),translation(UUID.randomUUID(),id,"Перевод"),null),alice).andExpect(status().isCreated())).path("id").asText();
        send(get(books()+"/"+id),bob).andExpect(status().isNotFound());
        send(get(progress(run)),bob).andExpect(status().isNotFound());
        send(command(put(progress(run)),position(hash('a'),10),1),bob).andExpect(status().isNotFound());
        send(command(patch(runs()+"/"+run),Map.of("status","FINISHED"),1),bob).andExpect(status().isNotFound());
        send(command(delete(books()+"/"+id),null,2),bob).andExpect(status().isNotFound());
        send(command(post(saved()),translation(UUID.randomUUID(),id,"x"),null),bob).andExpect(status().isNotFound());
        send(command(delete(saved()+"/"+savedId),null,1),bob).andExpect(status().isNotFound());
        send(get(saved()).param("bookId",id),bob).andExpect(status().isNotFound());
        assertThatThrownBy(()->jdbc.update("""
                INSERT INTO reading_runs(id,user_id,book_id,ordinal,status,origin,started_at,revision,created_at,updated_at)
                VALUES (?,?,?,1,'READING','SERVER',?,1,?,?)
                """,UUID.randomUUID(),bob.user().id(),UUID.fromString(id),Timestamp.from(NOW),Timestamp.from(NOW),Timestamp.from(NOW)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE reading_progress SET user_id=? WHERE run_id=?",bob.user().id(),UUID.fromString(run)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE saved_translations SET user_id=? WHERE id=?",bob.user().id(),UUID.fromString(savedId)))
                .isInstanceOf(DataIntegrityViolationException.class);
        send(get(saved()),bob).andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test void deletesBookHistoryButPreservesDetachedLikesAndRequiresExplicitRestore() throws Exception {
        String id=create(alice,hash('a'),"Remember the title").path("book").path("id").asText();
        JsonNode opened=body(send(command(post(books()+"/"+id+"/open"),null,1),alice).andExpect(status().isOk()));
        String run=opened.path("reading").path("id").asText();
        send(command(post(saved()),translation(UUID.randomUUID(),id,"Перевод"),null),alice).andExpect(status().isCreated());
        send(command(delete(books()+"/"+id),null,2),alice).andExpect(status().isNoContent());
        send(get(books()+"/"+id),alice).andExpect(status().isGone());
        send(get(saved()),alice).andExpect(jsonPath("$.items[0].bookId").isEmpty()).andExpect(jsonPath("$.items[0].bookSnapshot.title").value("Remember the title"));
        send(get("/api/v1/me/reading-history"),alice).andExpect(jsonPath("$.items.length()").value(0));
        send(command(put(progress(run)),position(hash('a'),10),1),alice).andExpect(status().isGone());
        send(command(post(books()),new CreateBook(UUID.randomUUID(),hash('a'),"EPUB","Book",null,null),null),alice)
                .andExpect(status().isGone()).andExpect(jsonPath("$.code").value("BOOK_DELETED"));
        send(command(post(books()+"/"+id+"/restore"),Map.of("title","Restored"),3),alice).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("NOT_STARTED"));
        send(command(post(books()+"/"+id+"/reading-runs"),Map.of("runId",run),4),alice).andExpect(status().isGone());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reading_progress",Integer.class)).isZero();
    }

    @Test void concurrentRetriesAndLikesDoNotDuplicateRows() throws Exception {
        String id=create(alice,hash('a'),"Concurrent").path("book").path("id").asText();
        ReaderPrincipal p=principal(alice); String sameKey=key();
        try (var pool=Executors.newFixedThreadPool(6)) {
            List<Callable<Object>> opens=java.util.stream.IntStream.range(0,6).mapToObj(i->(Callable<Object>)()->library.openBook(p,UUID.fromString(id),sameKey,"\"1\"").body()).toList();
            var results=pool.invokeAll(opens); JsonNode first=json.readTree(json.writeValueAsBytes(results.getFirst().get()));
            for (var result:results) assertThat(json.readTree(json.writeValueAsBytes(result.get()))).isEqualTo(first);
            List<Callable<Object>> likes=java.util.stream.IntStream.range(0,6).mapToObj(i->(Callable<Object>)()->library.saveTranslation(p,key(),
                    new SaveTranslation(UUID.randomUUID(),UUID.fromString(id),"phrase","context","перевод","объяснение","ru",null,null),false).body()).toList();
            for (var result:pool.invokeAll(likes)) result.get();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reading_runs",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM saved_translations",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM library_changes WHERE entity_type='TRANSLATION'",Integer.class)).isEqualTo(1);
    }

    @Test void synchronizesStableSnapshotsBoundedDeltasAndTombstones() throws Exception {
        String id=create(alice,hash('a'),"Snapshot").path("book").path("id").asText();
        send(command(post(books()+"/"+id+"/open"),null,1),alice).andExpect(status().isOk());
        JsonNode snapshot=body(send(command(post("/api/v1/library/sync-snapshots"),null,null),alice).andExpect(status().isOk()));
        assertThat(snapshot.path("items").size()).isEqualTo(3);
        String snapshotId=snapshot.path("snapshotId").asText();
        send(command(post(saved()),translation(UUID.randomUUID(),id,"After snapshot"),null),alice).andExpect(status().isCreated());
        JsonNode frozen=body(send(get("/api/v1/library/sync-snapshots/"+snapshotId),alice).andExpect(status().isOk()));
        assertThat(frozen.path("items").size()).isEqualTo(3);
        send(get("/api/v1/library/sync-snapshots/"+snapshotId),bob).andExpect(status().isGone());
        String cursor=snapshot.path("changesCursor").asText();
        JsonNode delta=body(send(get("/api/v1/library/changes").param("cursor",cursor),alice).andExpect(status().isOk()));
        assertThat(delta.path("items").size()).isEqualTo(1);
        assertThat(delta.path("items").get(0).path("entityType").asText()).isEqualTo("TRANSLATION");
        send(get("/api/v1/library/changes").param("cursor",delta.path("nextCursor").asText()),alice).andExpect(jsonPath("$.items.length()").value(0));
        send(command(delete(books()+"/"+id),null,2),alice).andExpect(status().isNoContent());
        JsonNode deleted=body(send(get("/api/v1/library/changes").param("cursor",delta.path("nextCursor").asText()),alice).andExpect(status().isOk()));
        assertThat(deleted.path("items").size()).isEqualTo(4);
        assertThat(deleted.path("items").get(3).path("operation").asText()).isEqualTo("DELETE");
        // A series fixes its upper boundary, even when new commands commit between pages.
        JsonNode first=body(send(get("/api/v1/library/changes").param("limit","1"),alice).andExpect(status().isOk()));
        long boundary=first.path("highWatermark").asLong();
        create(alice,hash('b'),"New concurrent book");
        long last=0;
        while (true) {
            for (JsonNode event:first.path("items")) { assertThat(event.path("sequence").asLong()).isGreaterThan(last).isLessThanOrEqualTo(boundary); last=event.path("sequence").asLong(); }
            if (!first.path("hasMore").asBoolean()) break;
            first=body(send(get("/api/v1/library/changes").param("limit","1").param("cursor",first.path("nextCursor").asText()),alice).andExpect(status().isOk()));
        }
        send(get("/api/v1/library/changes").param("cursor",first.path("nextCursor").asText()),alice).andExpect(jsonPath("$.items.length()").value(1));
    }

    @Test void expiresJournalAndSnapshotWithoutLosingDeletionMarkers() throws Exception {
        String id=create(alice,hash('a'),"Old").path("book").path("id").asText();
        JsonNode snapshot=body(send(command(post("/api/v1/library/sync-snapshots"),null,null),alice).andExpect(status().isOk()));
        send(command(delete(books()+"/"+id),null,1),alice).andExpect(status().isNoContent());
        jdbc.update("UPDATE library_changes SET created_at=?",Timestamp.from(NOW.minusSeconds(31L*86400)));
        jdbc.update("UPDATE library_operations SET expires_at=?",Timestamp.from(NOW.minusSeconds(1)));
        jdbc.update("UPDATE library_sync_snapshots SET expires_at=?",Timestamp.from(NOW.minusSeconds(1)));
        sync.cleanup();
        send(get("/api/v1/library/changes"),alice).andExpect(status().isGone()).andExpect(jsonPath("$.code").value("SYNC_CURSOR_EXPIRED"));
        send(get("/api/v1/library/sync-snapshots/"+snapshot.path("snapshotId").asText()),alice).andExpect(status().isGone());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM library_entity_tombstones",Integer.class)).isEqualTo(1);
        send(command(post(books()),new CreateBook(UUID.randomUUID(),hash('a'),"EPUB","Old",null,null),null),alice).andExpect(status().isGone());
        JsonNode fresh=body(send(command(post("/api/v1/library/sync-snapshots"),null,null),alice).andExpect(status().isOk()));
        assertThat(fresh.path("items").get(0).path("operation").asText()).isEqualTo("DELETE");
        send(get("/api/v1/library/changes").param("cursor",fresh.path("changesCursor").asText()),alice).andExpect(status().isOk());
    }

    @Test void importsOfflineDataWithoutDuplicatingBooksOrReplacingAnActiveReading() throws Exception {
        UUID id=UUID.randomUUID(); CreateBook b=new CreateBook(id,hash('a'),"EPUB","Imported",null,null);
        send(command(post(books()),b,null),alice).andExpect(status().isCreated());
        send(command(post(books()),new CreateBook(UUID.randomUUID(),hash('a'),"EPUB","Other title",null,null),null),alice)
                .andExpect(status().isOk()).andExpect(jsonPath("$.book.id").value(id.toString()));
        UUID old=UUID.randomUUID();
        ImportReading imported=new ImportReading(old,Status.FINISHED,NOW.minusSeconds(10000),NOW.minusSeconds(5000),null,new BigDecimal("45"));
        String importKey=key();
        send(operation(command(post(books()+"/"+id+"/import-reading"),imported,1),importKey),alice).andExpect(status().isCreated());
        send(operation(command(post(books()+"/"+id+"/import-reading"),imported,1),importKey),alice).andExpect(status().isCreated());
        UUID active=UUID.randomUUID();
        send(command(post(books()+"/"+id+"/reading-runs"),Map.of("runId",active),2),alice).andExpect(status().isCreated());
        ImportReading historical=new ImportReading(UUID.randomUUID(),Status.FINISHED,NOW.minusSeconds(30000),NOW.minusSeconds(20000),null,new BigDecimal("100"));
        send(command(post(books()+"/"+id+"/import-reading"),historical,3),alice).andExpect(status().isCreated());
        send(get(books()+"/"+id),alice).andExpect(jsonPath("$.status").value("READING")).andExpect(jsonPath("$.reading.id").value(active.toString()));
        send(command(post(saved()+"/import"),translation(UUID.randomUUID(),id.toString(),"guest saved"),null),alice).andExpect(status().isCreated())
                .andExpect(jsonPath("$.origin").value("GUEST_IMPORT"));
        ImportReading future=new ImportReading(UUID.randomUUID(),Status.FINISHED,NOW.plusSeconds(400),NOW.plusSeconds(500),null,BigDecimal.ZERO);
        send(command(post(books()+"/"+id+"/import-reading"),future,4),alice).andExpect(status().isBadRequest());
    }

    @Test void paginatesBooksHistoryAndLikesAndRejectsCrossOwnerCursors() throws Exception {
        for (char c='a';c<='c';c++) {
            String id=create(alice,hash(c),"Книга "+c).path("book").path("id").asText();
            JsonNode opened=body(send(command(post(books()+"/"+id+"/open"),null,1),alice).andExpect(status().isOk()));
            send(command(patch(runs()+"/"+opened.path("reading").path("id").asText()),Map.of("status","FINISHED"),1),alice).andExpect(status().isOk());
            send(command(post(saved()),translation(UUID.randomUUID(),id,"saved"),null),alice).andExpect(status().isCreated());
        }
        for (String route:List.of(books()+"?sort=title",saved(),"/api/v1/me/reading-history")) {
            var seen=new HashSet<String>(); String cursor=null;
            do {
                var request=get(route).param("limit","1"); if (cursor!=null) request.param("cursor",cursor);
                JsonNode page=body(send(request,alice).andExpect(status().isOk()));
                assertThat(page.path("items").size()).isEqualTo(1);
                JsonNode item=page.path("items").get(0); String itemId=item.has("book")?item.path("book").path("id").asText():item.path("id").asText();
                assertThat(seen.add(itemId)).isTrue();
                cursor=page.path("nextCursor").isNull()?null:page.path("nextCursor").asText();
                if (cursor!=null) send(get(route).param("limit","1").param("cursor",cursor),bob).andExpect(status().isBadRequest());
            } while (cursor!=null);
            assertThat(seen).hasSize(3);
        }
        send(get(books()).param("limit","0"),alice).andExpect(status().isBadRequest());
        send(get(books()).param("cursor","garbage"),alice).andExpect(status().isBadRequest());
    }

    @Test void validatesLocatorsPayloadAndGuestAccessAndPublishesOpenApi() throws Exception {
        JsonNode guest=body(mvc.perform(post("/api/v1/guest-sessions").header("X-Firebase-AppCheck",appCheck)).andExpect(status().isCreated()));
        mvc.perform(get(books()).header("X-Firebase-AppCheck",appCheck).header("Authorization","Bearer "+guest.path("accessToken").asText()))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_REQUIRED"));
        mvc.perform(get(books()).header("Authorization","Bearer "+alice.accessToken())).andExpect(status().isUnauthorized());
        String id=create(alice,hash('a'),"Valid").path("book").path("id").asText();
        JsonNode opened=body(send(command(post(books()+"/"+id+"/open"),null,1),alice).andExpect(status().isOk()));
        String run=opened.path("reading").path("id").asText();
        send(command(put(progress(run)),position(hash('b'),20),1),alice).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("LOCATOR_INVALID"));
        send(command(put(progress(run)),position(hash('a'),101),1),alice).andExpect(status().isBadRequest());
        send(command(put(progress(run)),new SaveProgress(new Locator(1,"EPUB",hash('a'),"chapter.xhtml",new Position("UNKNOWN","opaque"),null),BigDecimal.TEN,null),1),alice)
                .andExpect(status().isBadRequest());
        send(command(patch(books()+"/"+id),Map.of("userId",bob.user().id()),2),alice).andExpect(status().isBadRequest());
        send(command(post(saved()),translation(UUID.randomUUID(),id,"x".repeat(12001)),null),alice).andExpect(status().isBadRequest());
        send(command(post(books()),new CreateBook(UUID.randomUUID(),hash('c'),"PDF","Unsupported",null,null),null),alice).andExpect(status().isBadRequest());
        JsonNode api=body(mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()));
        assertThat(api.path("paths").has(books())).isTrue();
        assertThat(api.path("paths").has(saved())).isTrue();
        Map<String,Integer> expectedGroups=Map.ofEntries(
                Map.entry("Гостевые сессии",2), Map.entry("Авторизация и сессии аккаунта",5),
                Map.entry("Профиль и настройки",4), Map.entry("Анализ текста",1), Map.entry("Иллюстрации",3),
                Map.entry("Книги",6), Map.entry("Чтение и прогресс",6), Map.entry("История и статистика чтения",2),
                Map.entry("Сохранённые переводы",4), Map.entry("Синхронизация библиотеки",3));
        Map<String,Integer> actualGroups=new java.util.HashMap<>();
        api.path("paths").fields().forEachRemaining(path -> {
            if (path.getKey().startsWith("/api/v1/")) {
                path.getValue().fields().forEachRemaining(operation -> {
                    if (List.of("get","post","put","patch","delete").contains(operation.getKey())) {
                        JsonNode tags=operation.getValue().path("tags");
                        assertThat(tags.size()).as("%s %s",operation.getKey(),path.getKey()).isEqualTo(1);
                        actualGroups.merge(tags.get(0).asText(),1,Integer::sum);
                    }
                });
            }
        });
        assertThat(actualGroups).containsExactlyInAnyOrderEntriesOf(expectedGroups);
        mvc.perform(get("/v3/api-docs/swagger-config")).andExpect(status().isOk())
                .andExpect(jsonPath("$.docExpansion").value("none"));
    }

    @Test void accountDeletionCascadesAllLibraryDataAndRejectsAlreadyAuthenticatedWrites() throws Exception {
        String id=create(alice,hash('a'),"Delete account").path("book").path("id").asText();
        send(command(post(saved()),translation(UUID.randomUUID(),id,"Private translation"),null),alice).andExpect(status().isCreated());
        send(command(post("/api/v1/library/sync-snapshots"),null,null),alice).andExpect(status().isOk());
        ReaderPrincipal p=principal(alice);
        accounts.lifecycle(p,"alice",true);
        assertThatThrownBy(()->library.updateBook(p,UUID.fromString(id),key(),"\"1\"",new UpdateBook("Late",null,null,null)))
                .isInstanceOf(LibraryException.class);
        accountMaintenance.run();
        for (String table:List.of("library_books","reading_runs","reading_progress","saved_translations","library_changes","library_operations","library_sync_snapshots","library_sync_state","library_entity_tombstones"))
            assertThat(jdbc.queryForObject("SELECT count(*) FROM "+table+" WHERE user_id=?",Integer.class,alice.user().id())).as(table).isZero();
        assertThatThrownBy(()->library.createBook(p,key(),new CreateBook(UUID.randomUUID(),hash('b'),"EPUB","Too late",null,null)))
                .isInstanceOf(LibraryException.class);
    }

    @Test void concurrentFinishAndPositionHaveOneConsistentOrder() throws Exception {
        String id=create(alice,hash('a'),"Concurrent finish").path("book").path("id").asText();
        JsonNode opened=body(send(command(post(books()+"/"+id+"/open"),null,1),alice).andExpect(status().isOk()));
        UUID run=UUID.fromString(opened.path("reading").path("id").asText()); ReaderPrincipal p=principal(alice);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var position=pool.submit(()-> {
                try { return library.saveProgress(p,run,key(),"\"1\"",position(hash('a'),50)).status(); }
                catch (LibraryException ex) { return ex.status(); }
            });
            var finish=pool.submit(()->library.changeReading(p,run,Status.FINISHED,key(),"\"1\""));
            int positionStatus=position.get(); assertThat(positionStatus).isIn(200,409); assertThat(finish.get().status()).isEqualTo(200);
            JsonNode current=body(send(get(progress(run.toString())),alice).andExpect(status().isOk()));
            assertThat(current.path("percent").asInt()).isEqualTo(positionStatus==200?50:0);
            send(command(put(progress(run.toString())),position(hash('a'),60),current.path("revision").asInt()),alice).andExpect(status().isConflict());
        }
    }

    @Test void deletionWinsAgainstAWriteAlreadyWaitingForTheOwnerLock() throws Exception {
        UUID id=UUID.fromString(create(alice,hash('a'),"Race with deletion").path("book").path("id").asText());
        ReaderPrincipal p=principal(alice);
        try (var pool=Executors.newSingleThreadExecutor()) {
            var pending=new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<?>>();
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                jdbc.query("SELECT id FROM users WHERE id=? FOR UPDATE",rs->{},alice.user().id());
                pending.set(pool.submit(()->library.updateBook(p,id,key(),"\"1\"",new UpdateBook("Must not appear",null,null,null))));
                await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(()->assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type='Lock' AND query LIKE 'SELECT status,auth_revocation_pending FROM users%'",Integer.class)).isPositive());
                accounts.lifecycle(p,"alice",true);
            });
            assertThatThrownBy(()->pending.get().get()).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(LibraryException.class);
        }
        assertThat(jdbc.queryForObject("SELECT title FROM library_books WHERE id=?",String.class,id)).isEqualTo("Race with deletion");
        accountMaintenance.run();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM library_books",Integer.class)).isZero();
    }

    @Test void paginatesMaterializedSnapshotsWithoutMixingLaterChanges() throws Exception {
        UUID id=UUID.fromString(create(alice,hash('a'),"Large snapshot").path("book").path("id").asText());
        ReaderPrincipal p=principal(alice);
        for (int i=0;i<205;i++) library.saveTranslation(p,key(),new SaveTranslation(UUID.randomUUID(),id,"phrase "+i,"context","перевод","объяснение","ru",null,null),false);
        JsonNode snapshot=body(send(command(post("/api/v1/library/sync-snapshots"),null,null),alice).andExpect(status().isOk()));
        assertThat(snapshot.path("items").size()).isEqualTo(200);
        library.saveTranslation(p,key(),new SaveTranslation(UUID.randomUUID(),id,"later","context","перевод","объяснение","ru",null,null),false);
        JsonNode remaining=body(send(get("/api/v1/library/sync-snapshots/"+snapshot.path("snapshotId").asText())
                .param("cursor",snapshot.path("nextCursor").asText()),alice).andExpect(status().isOk()));
        assertThat(remaining.path("items").size()).isEqualTo(6);
        assertThat(remaining.path("nextCursor").isNull()).isTrue();
        send(get("/api/v1/library/changes").param("cursor",snapshot.path("changesCursor").asText()),alice).andExpect(jsonPath("$.items.length()").value(1));
    }

    @Test void appliesASeparateLibraryRateLimitWithoutConsumingAiQuota() throws Exception {
        create(alice,hash('a'),"Rate limit");
        jdbc.update("UPDATE api_usage SET used=10000 WHERE operation='library'");
        send(get(books()),alice).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("LIBRARY_RATE_LIMIT"))
                .andExpect(header().exists("Retry-After"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_usage WHERE operation IN ('analysis','illustration')",Integer.class)).isZero();
    }

    private JsonNode create(AccountSessions.LoginReply login,String hash,String title) throws Exception {
        return body(send(command(post(books()),new CreateBook(UUID.randomUUID(),hash,"EPUB",title,"Author",null),null),login).andExpect(status().isCreated()));
    }
    private SaveProgress position(String hash,int percent) {
        return new SaveProgress(new Locator(1,"EPUB",hash,"OEBPS/chapter.xhtml",new Position("EPUB_CFI","epubcfi(/6/2!/4/2/1:10)"),null),BigDecimal.valueOf(percent),NOW);
    }
    private Map<String,Object> translation(UUID id,String book,String translation) {
        var fields=new java.util.LinkedHashMap<String,Object>(); fields.put("id",id); fields.put("bookId",book);
        fields.put("selectedText","He kicked the bucket"); fields.put("context","After a long illness, he finally kicked the bucket.");
        fields.put("translation",translation); fields.put("explanation","Meaning in this context"); fields.put("targetLanguage","ru"); return fields;
    }
    private MockHttpServletRequestBuilder command(MockHttpServletRequestBuilder request,Object payload,Integer revision) throws Exception {
        request.header("Idempotency-Key",key()); if (revision!=null) request.header("If-Match","\""+revision+"\"");
        if (payload!=null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(payload)); return request;
    }
    private ResultActions send(MockHttpServletRequestBuilder request,AccountSessions.LoginReply login) throws Exception {
        return mvc.perform(request.header("X-Firebase-AppCheck",appCheck).header("Authorization","Bearer "+login.accessToken()));
    }
    private MockHttpServletRequestBuilder operation(MockHttpServletRequestBuilder request,String key) {
        return request.with(r->{r.removeHeader("Idempotency-Key");r.addHeader("Idempotency-Key",key);return r;});
    }
    private ReaderPrincipal principal(AccountSessions.LoginReply login) {
        String scope=jdbc.queryForObject("SELECT cache_scope FROM guest_sessions WHERE id=?",String.class,login.sessionId());
        return new ReaderPrincipal(login.user().id(),login.sessionId(),APP,scope);
    }
    private JsonNode body(ResultActions result) throws Exception { return json.readTree(result.andReturn().getResponse().getContentAsByteArray()); }
    private static String key() { return UUID.randomUUID().toString(); }
    private static String hash(char c) { return String.valueOf(c).repeat(64); }
    private static String books() { return "/api/v1/library/books"; }
    private static String runs() { return "/api/v1/library/reading-runs"; }
    private static String saved() { return "/api/v1/me/saved-translations"; }
    private static String progress(String run) { return runs()+"/"+run+"/progress"; }
}
