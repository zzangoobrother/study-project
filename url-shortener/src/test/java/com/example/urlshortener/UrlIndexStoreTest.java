package com.example.urlshortener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

class UrlIndexStoreTest extends IntegrationTestSupport {

    @Autowired
    private UrlIndexStore store;

    @Autowired
    private JdbcTemplate jdbc;

    // 테스트마다 고유 URL 을 쓰므로 자기가 넣은 행만 지운다
    private final byte[] hash = UrlHasher.sha256("https://example.com/url-index-" + UUID.randomUUID());

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM url_index WHERE url_hash = ?", (Object) hash);
    }

    @Test
    void findsInsertedKey() {
        store.insert(hash, "abc123");

        assertThat(store.findShortKey(hash)).isEqualTo(Optional.of("abc123"));
    }

    @Test
    void emptyWhenAbsent() {
        assertThat(store.findShortKey(hash)).isEmpty();
    }

    @Test
    void duplicateHashThrows() {
        store.insert(hash, "first1");

        assertThatThrownBy(() -> store.insert(hash, "second"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(store.findShortKey(hash)).contains("first1");
    }
}
