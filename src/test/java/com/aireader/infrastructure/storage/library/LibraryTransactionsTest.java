package com.aireader.infrastructure.storage.library;

import com.aireader.application.port.LibraryException;
import com.aireader.domain.ReaderPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.time.Clock;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class LibraryTransactionsTest {
    @Test void featureFlagAndAccountRequirementFailBeforeAnyDatabaseAccess() {
        var jdbc=mock(JdbcTemplate.class);
        var transactions=new PostgresLibraryTransactions(jdbc,new ObjectMapper(),Clock.systemUTC(),
                new LibraryProperties(false,600,20000,33554432),mock(PlatformTransactionManager.class));
        var account=new ReaderPrincipal(UUID.randomUUID(),UUID.randomUUID(),"app","scope");
        assertThatThrownBy(()->transactions.read(account,()->"private")).isInstanceOfSatisfying(LibraryException.class,
                ex->{org.assertj.core.api.Assertions.assertThat(ex.status()).isEqualTo(503);org.assertj.core.api.Assertions.assertThat(ex.code()).isEqualTo("LIBRARY_DISABLED");});
        var guest=new ReaderPrincipal(null,UUID.randomUUID(),"app","scope");
        assertThatThrownBy(()->transactions.read(guest,()->"private")).isInstanceOfSatisfying(LibraryException.class,
                ex->org.assertj.core.api.Assertions.assertThat(ex.code()).isEqualTo("ACCOUNT_REQUIRED"));
        verifyNoInteractions(jdbc);
    }
}
