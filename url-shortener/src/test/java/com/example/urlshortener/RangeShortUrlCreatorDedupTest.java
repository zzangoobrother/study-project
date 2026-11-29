package com.example.urlshortener;

import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.CannotCreateTransactionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

// Spring 없이 url_index 중복 제거 흐름과 쓰기 순서를 검증하는 단위 테스트
class RangeShortUrlCreatorDedupTest {

    private static final String URL = "https://example.com/a";

    private RangeNumberIssuer issuer;
    private ShortUrlInserter inserter;
    private UrlIndexStore urlIndex;
    private RangeShortUrlCreator creator;
    private final byte[] hash = UrlHasher.sha256(URL);

    @BeforeEach
    void setUp() {
        issuer = mock(RangeNumberIssuer.class);
        inserter = mock(ShortUrlInserter.class);
        urlIndex = mock(UrlIndexStore.class);
        when(issuer.next()).thenReturn(0L, 1L, 2L, 3L, 4L, 5L);
        when(urlIndex.findShortKey(any(byte[].class))).thenReturn(Optional.empty());
        creator = new RangeShortUrlCreator(issuer, inserter, urlIndex, 42L, 5);
    }

    private static String keyOf(long n) {
        return Base62.encodePadded(FeistelPermutation.forShortKey(42L).permute(n), 7);
    }

    @Test
    void returnsIndexedKeyWithoutIssuing() {
        when(urlIndex.findShortKey(aryEq(hash))).thenReturn(Optional.of("abc1234"));

        assertThat(creator.create(URL)).isEqualTo("abc1234");
        verifyNoInteractions(issuer, inserter);
    }

    @Test
    void writesShortUrlBeforeIndex() {
        String key = creator.create(URL);

        assertThat(key).isEqualTo(keyOf(0));
        InOrder order = inOrder(inserter, urlIndex);
        order.verify(inserter).insert(argThat(s -> key.equals(s.getShortKey()) && URL.equals(s.getOriginalUrl())));
        order.verify(urlIndex).insert(aryEq(hash), eq(key));
    }

    @Test
    void indexConflictReturnsWinnerKey() {
        when(urlIndex.findShortKey(any(byte[].class)))
                .thenReturn(Optional.empty(), Optional.of("WINNER1"));
        doThrow(new DuplicateKeyException("dup")).when(urlIndex).insert(any(byte[].class), any());

        assertThat(creator.create(URL)).isEqualTo("WINNER1");
        // 승자 재조회도 같은 해시로 한다
        verify(urlIndex, times(2)).findShortKey(aryEq(hash));
    }

    @Test
    void indexConflictWithoutWinnerReturnsOwnKey() {
        doThrow(new DuplicateKeyException("dup")).when(urlIndex).insert(any(byte[].class), any());

        assertThat(creator.create(URL)).isEqualTo(keyOf(0));
        verify(urlIndex, times(2)).findShortKey(aryEq(hash));
    }

    @Test
    void indexConflictWinnerReadFailureReturnsOwnKey() {
        when(urlIndex.findShortKey(any(byte[].class)))
                .thenReturn(Optional.empty())
                .thenThrow(new DataAccessResourceFailureException("down"));
        doThrow(new DuplicateKeyException("dup")).when(urlIndex).insert(any(byte[].class), any());

        assertThat(creator.create(URL)).isEqualTo(keyOf(0));
    }

    @Test
    void indexInsertTxBeginFailureReturnsOwnKey() {
        // REQUIRES_NEW 프록시의 커넥션 획득 실패는 DataAccessException 이 아니라 TransactionException 이다
        doThrow(new CannotCreateTransactionException("x")).when(urlIndex).insert(any(byte[].class), any());

        assertThat(creator.create(URL)).isEqualTo(keyOf(0));
    }

    @Test
    void winnerReadTxBeginFailureReturnsOwnKey() {
        when(urlIndex.findShortKey(any(byte[].class)))
                .thenReturn(Optional.empty())
                .thenThrow(new CannotCreateTransactionException("x"));
        doThrow(new DuplicateKeyException("dup")).when(urlIndex).insert(any(byte[].class), any());

        assertThat(creator.create(URL)).isEqualTo(keyOf(0));
    }

    @Test
    void indexFailureReturnsOwnKey() {
        doThrow(new DataAccessResourceFailureException("down")).when(urlIndex).insert(any(byte[].class), any());

        assertThat(creator.create(URL)).isEqualTo(keyOf(0));
    }

    @Test
    void shortUrlCollisionSkipsNumberThenIndexes() {
        doThrow(new DataIntegrityViolationException("dup")).doNothing().when(inserter).insert(any(ShortUrl.class));

        assertThat(creator.create(URL)).isEqualTo(keyOf(1));
        verify(urlIndex).insert(aryEq(hash), eq(keyOf(1)));
    }

    @Test
    void exhaustionWritesNoIndex() {
        doThrow(new DataIntegrityViolationException("dup")).when(inserter).insert(any(ShortUrl.class));

        assertThatThrownBy(() -> creator.create(URL)).isInstanceOf(ShortKeyGenerationException.class);
        verify(urlIndex, never()).insert(any(byte[].class), any());
    }
}
