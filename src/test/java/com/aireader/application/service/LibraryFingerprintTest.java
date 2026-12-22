package com.aireader.application.service;

import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

class LibraryFingerprintTest {
    @Test void normalizesUnicodeAndWindowsLineEndingsButPreservesMeaningfulWhitespace() {
        String base=fingerprint(null,"caf\u00e9","line\nnext","translation","explanation");
        assertThat(fingerprint(null,"cafe\u0301","line\r\nnext","translation","explanation")).isEqualTo(base);
        assertThat(fingerprint(null,"caf\u00e9 ","line\nnext","translation","explanation")).isNotEqualTo(base);
    }
    @Test void separatesBooksVariantsAndUnambiguousFieldBoundaries() {
        String base=fingerprint(null,"a","bc","translation","explanation");
        assertThat(fingerprint(null,"ab","c","translation","explanation")).isNotEqualTo(base);
        assertThat(fingerprint(UUID.randomUUID(),"a","bc","translation","explanation")).isNotEqualTo(base);
        assertThat(fingerprint(null,"a","bc","another translation","explanation")).isNotEqualTo(base);
        assertThat(fingerprint(null,"a","bc","translation","another explanation")).isNotEqualTo(base);
    }
    private String fingerprint(UUID book,String selected,String context,String translation,String explanation) {
        return LibraryService.translationFingerprint(book,selected,context,translation,explanation,"ru");
    }
}
