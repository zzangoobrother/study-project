package com.example.urlshortener;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * URL 해시 -> 짧은 키 인덱스(url_index) 의 읽기·쓰기를 각각 독립 트랜잭션으로 실행한다.
 *
 * <p>왜 별도 빈인가: @Transactional 은 프록시로 동작하므로 같은 클래스 안에서 호출(자기 호출)하면
 * REQUIRES_NEW 가 조용히 무시된다. 호출자(RangeShortUrlCreator)와 합치지 말 것.
 *
 * <p>왜 일부러 별도 트랜잭션인가: short_url 쓰기와 url_index 쓰기를 한 트랜잭션으로 묶지 않는다.
 * KV 저장소나 샤드에는 다중 항목 트랜잭션이 없는 상황을 흉내 낸 것이다. RDB 라면 트랜잭션 하나로 묶는다.
 *
 * <p>왜 최신 읽기가 REQUIRES_NEW readOnly 인가: 호출자 트랜잭션의 REPEATABLE READ 스냅샷에 갇혀
 * 다른 트랜잭션이 방금 커밋한 행을 못 보는 일을 피한다(ShortUrlFreshReader 와 같은 이유).
 *
 * <p>왜 외래 키가 없는가: 두 가지 이유다. 첫째, KV 저장소나 샤드에는 외래 키가 없으므로 그런 구조로 옮겨도
 * 성립해야 한다. 둘째, 외래 키가 있으면 끊긴 인덱스를 만들 수 없어 끊긴 인덱스 시연(claim 3)이 불가능해진다.
 */
@Component
class UrlIndexStore {

    private final JdbcTemplate jdbc;

    UrlIndexStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** PK(url_hash) 충돌이면 DataIntegrityViolationException(DuplicateKeyException) 이 나간다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void insert(byte[] urlHash, String shortKey) {
        jdbc.update("INSERT INTO url_index (url_hash, short_key, created_at) VALUES (?, ?, ?)",
                urlHash, shortKey, Timestamp.from(Instant.now()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<String> findShortKey(byte[] urlHash) {
        return jdbc.query("SELECT short_key FROM url_index WHERE url_hash = ?",
                (rs, i) -> rs.getString(1), (Object) urlHash).stream().findFirst();
    }
}
