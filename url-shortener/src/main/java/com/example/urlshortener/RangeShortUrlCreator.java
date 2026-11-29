package com.example.urlshortener;

import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/**
 * 범위 할당 카운터 번호를 Feistel 순열로 섞어 7자리 Base62 키를 만든다.
 *
 * <p>range 키끼리는 충돌하지 않는다(번호가 유일하고 순열은 일대일 대응이다).
 * UNIQUE 위반은 같은 DB 에 다른 전략이 만든 키가 남아 있을 때만 생긴다.
 */
@Component
@ConditionalOnProperty(name = "shortener.key-strategy", havingValue = "range")
class RangeShortUrlCreator implements ShortUrlCreator {

    private static final Logger log = LoggerFactory.getLogger(RangeShortUrlCreator.class);

    private static final int KEY_LENGTH = 7;

    private final RangeNumberIssuer issuer;
    private final ShortUrlInserter inserter;
    private final UrlIndexStore urlIndex;
    private final FeistelPermutation feistel;
    private final int maxAttempts;

    RangeShortUrlCreator(RangeNumberIssuer issuer,
                         ShortUrlInserter inserter,
                         UrlIndexStore urlIndex,
                         @Value("${shortener.range.feistel-secret}") long feistelSecret,
                         @Value("${shortener.range.max-attempts:5}") int maxAttempts) {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be positive: " + maxAttempts);
        }
        this.issuer = issuer;
        this.inserter = inserter;
        this.urlIndex = urlIndex;
        this.feistel = FeistelPermutation.forShortKey(feistelSecret);
        this.maxAttempts = maxAttempts;
    }

    // 의도적으로 create 에 @Transactional 을 붙이지 않는다.
    // 루프 전체를 하나의 트랜잭션으로 묶으면 UNIQUE 위반 시 트랜잭션이 rollback-only 로 표시되어
    // 재시도에 성공해도 커밋 시점에 UnexpectedRollbackException 이 발생한다.
    // 시도 1회의 INSERT 는 ShortUrlInserter 의 REQUIRES_NEW 트랜잭션에서 실행하므로, 호출자에 바깥 트랜잭션이
    // 있어도 실패한 시도만 롤백되고 바깥 트랜잭션은 오염되지 않는다.
    // DataIntegrityViolationException 은 insert 호출 바깥에서 잡아야 한다 (안에서 잡으면 이미 rollback-only 가 된 뒤다).
    //
    // 쓰기 순서: 가리켜지는 쪽(short_url)을 먼저 쓰고, 가리키는 쪽(url_index)을 나중에 쓴다.
    // 순서를 반대로 하면 url_index 만 남고 short_url 이 없는 끊긴 인덱스가 생겨, 이후 같은 URL 요청이
    // 존재하지 않는 키를 영원히 돌려준다. 이 순서면 중간에 죽어도 고아 short_url 한 행이 남을 뿐이다.
    // 두 쓰기는 일부러 별도 트랜잭션이다 (KV 저장소처럼 다중 항목 트랜잭션이 없는 상황을 가정).
    //
    // url_index 쓰기 실패는 생성을 실패시키지 않는다. short_url 은 이미 커밋되어 키가 유효하므로,
    // 인덱스는 중복 제거 최적화일 뿐이다. 실패하면 이 URL 에 키가 여러 개 생길 수 있을 뿐 정합성은 깨지지 않는다.
    @Override
    public String create(String originalUrl) {
        byte[] urlHash = UrlHasher.sha256(originalUrl);
        Optional<String> existing = urlIndex.findShortKey(urlHash);
        if (existing.isPresent()) {
            return existing.get();
        }

        String key = insertShortUrl(originalUrl);
        return indexOrResolveWinner(urlHash, key);
    }

    private String insertShortUrl(String originalUrl) {
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String key = Base62.encodePadded(feistel.permute(issuer.next()), KEY_LENGTH);
            try {
                // 시도마다 새 엔티티를 만든다 (실패한 엔티티를 재사용하지 않는다)
                inserter.insert(ShortUrl.create(originalUrl, key));
                return key;
            } catch (DataIntegrityViolationException e) {
                // 다른 전략이 같은 키를 이미 썼다. 그 번호는 버리고 다음 번호로 넘어간다.
            }
        }
        log.warn("범위 키 생성 재시도 소진: 시도 {}회, 모두 UNIQUE 위반 (다른 전략이 만든 키와 충돌)", maxAttempts);
        throw new ShortKeyGenerationException(maxAttempts);
    }

    private String indexOrResolveWinner(byte[] urlHash, String ownKey) {
        try {
            urlIndex.insert(urlHash, ownKey);
            return ownKey;
        } catch (DataIntegrityViolationException e) {
            // 동시 요청이 먼저 인덱스를 차지했다. 그 키를 따른다. (DataAccessException 의 하위 타입이라 먼저 잡는다)
            return readWinnerOrOwn(urlHash, ownKey);
        } catch (DataAccessException | TransactionException e) {
            // REQUIRES_NEW 프록시의 커넥션 획득 실패(CannotCreateTransactionException)나 커밋 실패(TransactionSystemException)는
            // DataAccessException 이 아니므로 함께 잡는다. short_url 은 이미 커밋됐으니 인덱스 때문에 생성을 실패시키지 않는다.
            log.warn("url_index 쓰기 실패, 인덱스 없이 자기 키를 반환한다: {}", ownKey, e);
            return ownKey;
        }
    }

    // catch 블록 안에서 던진 예외는 같은 try 의 다른 catch 가 잡지 못하므로 재조회 실패를 여기서 따로 처리한다.
    private String readWinnerOrOwn(byte[] urlHash, String ownKey) {
        try {
            return urlIndex.findShortKey(urlHash).orElseGet(() -> {
                log.warn("url_index 충돌 후 승자 키를 읽지 못해 자기 키를 반환한다: {}", ownKey);
                return ownKey;
            });
        } catch (DataAccessException | TransactionException e) {
            log.warn("url_index 승자 키 재조회 실패, 자기 키를 반환한다: {}", ownKey, e);
            return ownKey;
        }
    }
}
