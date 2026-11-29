# URL 단축 url_index 중복 제거와 쓰기 순서 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** range 전략에 `url_index`(SHA-256(url) → 키) 중복 제거를 추가하고, `short_url` 을 먼저·`url_index` 를 나중에 별도 트랜잭션으로 쓰는 순서 원칙을 실패 주입 테스트로 증명한다.

**Architecture:**
- `UrlHasher` 가 URL 의 SHA-256 을 만든다.
- `UrlIndexStore` 는 인덱스 쓰기(REQUIRES_NEW)와 최신 읽기(REQUIRES_NEW readOnly)를 맡는 별도 빈이다.
- `RangeShortUrlCreator` 는 흐름을 이렇게 바꾼다: 인덱스 조회 → `short_url` 쓰기 → 인덱스 쓰기 → 충돌이면 상대 키 반환, 그 밖의 오류면 자기 키 반환.

**Tech Stack:** Java 21, Spring Boot 3.5.4, Spring JDBC(`JdbcTemplate`), MySQL 8.4, JUnit 5, AssertJ, Mockito, Testcontainers(싱글톤 MySQL + Redis)

**Spec:** `docs/superpowers/specs/2026-11-29-url-shortener-url-index-design.md`

## Global Constraints
- 주석, 커밋 메시지, 문서는 한국어로 쓴다.
  - 커밋 형식은 `feat : …` / `test : …` / `docs : …` 이다(콜론 앞에 공백).
  - 커밋 끝에 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` 를 붙인다.
- Gradle 은 반드시 `JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home` 으로 실행한다.
  - 명령: `cd /Users/choeseongang/IdeaProjects/study-project && JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home ./gradlew :url-shortener:test --tests '<패턴>'`
- Docker 가 켜져 있어야 한다. 꺼져 있으면 직접 켜지 말고 보고한다.
- `git add` 는 이 계획의 파일만 지정한다.
  - `gradlew`, `*.hprof`, `.superpowers/` 등 무관한 파일은 절대 커밋하지 않는다.
  - push 하지 않는다.
- 패키지는 `com.example.urlshortener` 이고 package-private 를 기본으로 한다.
- 두 쓰기(`short_url`, `url_index`)는 **반드시 별도 트랜잭션**이고 순서는 `short_url` → `url_index` 다. 한 트랜잭션으로 묶지 않는다.
- `url_index.short_key` 에 외래 키를 걸지 않는다.
- 인덱스 쓰기 결과에 따른 반환값:
  - PK 충돌이면 최신 읽기로 상대 키를 읽어 반환한다. 읽기가 비면 자기 키를 반환한다.
  - 그 밖의 `DataAccessException` 이면 warn 로그를 남기고 자기 키를 반환한다.
  - 어느 경우에도 생성을 실패시키지 않는다.
- `@Nested` 와 `@TestPropertySource`/`@MockitoBean` 조합은 동작하지 않는다. 가짜 주입은 생성기를 `new` 로 조립한다.
- 테스트마다 고유한 URL(UUID 포함)을 쓰고, 직접 넣은 `url_index`·`short_url` 행은 정리한다.

## Review Focus
1. 경로의 대소문자만 다른 URL(`…/X` 와 `…/x`)은 다른 해시이므로 다른 키를 받아야 한다. 정규화는 비목표다. → Task 1
2. 한글 같은 비 ASCII URL 의 해시는 UTF-8 기준으로 안정적이어야 한다. → Task 1
3. 키 발급이 모두 실패하면(503) `url_index` 에 아무것도 쓰지 않아야 한다. → Task 2
4. 인덱스 적중 시에는 번호를 발급하지도, `short_url` 을 쓰지도 않아야 한다. 번호 낭비와 고아 행을 만들지 않는다. → Task 2
5. 동시 요청으로 생긴 고아 행의 키도 정상적으로 리다이렉트되어야 한다. → Task 3

---

### Task 1: url_index 테이블, UrlHasher, UrlIndexStore

**Files:**
- Modify: `url-shortener/src/main/resources/schema.sql` (끝에 `url_index` 테이블)
- Create: `url-shortener/src/main/java/com/example/urlshortener/UrlHasher.java`
- Create: `url-shortener/src/main/java/com/example/urlshortener/UrlIndexStore.java`
- Test: `url-shortener/src/test/java/com/example/urlshortener/UrlHasherTest.java` (단위)
- Test: `url-shortener/src/test/java/com/example/urlshortener/UrlIndexStoreTest.java` (통합)

**Interfaces:**
- Produces:
  - `final class UrlHasher` 의 `static byte[] sha256(String url)`
    - URL 을 UTF-8 로 바꿔 SHA-256 을 구한다. 항상 32바이트다.
  - `@Component class UrlIndexStore`
    - 생성자 `(JdbcTemplate jdbc)`
    - `@Transactional(propagation = REQUIRES_NEW) public void insert(byte[] urlHash, String shortKey)`: PK 충돌이면 `DataIntegrityViolationException`(DuplicateKeyException) 이 나간다.
    - `@Transactional(propagation = REQUIRES_NEW, readOnly = true) public Optional<String> findShortKey(byte[] urlHash)`
  - 테이블 SQL (스펙 그대로):
    ```sql
    CREATE TABLE IF NOT EXISTS url_index (
        url_hash   BINARY(32)  NOT NULL PRIMARY KEY,
        short_key  VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
        created_at DATETIME(6) NOT NULL
    );
    ```

- [ ] **Step 1: 실패하는 테스트 작성**
  - `UrlHasherTest`
    - `isDeterministic32Bytes`: 같은 URL 의 해시가 같고(`assertThat(a).isEqualTo(b)`) 길이가 32다.
    - `differsByCase` (Review Focus 1): `https://example.com/X` 와 `https://example.com/x` 의 해시가 다르다.
    - `hashesUtf8Stably` (Review Focus 2): `https://example.com/한글` 의 해시가 `MessageDigest.getInstance("SHA-256").digest(url.getBytes(UTF_8))` 와 같다.
  - `UrlIndexStoreTest extends IntegrationTestSupport`. 테스트마다 고유 URL 로 hash 를 만들고 `@AfterEach` 에서 그 행을 지운다.
    - `findsInsertedKey`: insert 후 `findShortKey(hash)` 는 `Optional.of(key)` 다.
    - `emptyWhenAbsent`: 없는 hash 는 `Optional.empty()` 다.
    - `duplicateHashThrows`: 같은 hash 로 두 번 insert 하면 두 번째가 `DataIntegrityViolationException` 이고, 저장된 키는 첫 번째 값 그대로다.
- [ ] **Step 2: 실패 확인** — `--tests 'com.example.urlshortener.UrlHasherTest' --tests 'com.example.urlshortener.UrlIndexStoreTest'`. Expected: 컴파일 실패
- [ ] **Step 3: 구현**
  - `UrlIndexStore` 는 `JdbcTemplate` 으로 `INSERT INTO url_index (url_hash, short_key, created_at) VALUES (?, ?, ?)` 와 `SELECT short_key FROM url_index WHERE url_hash = ?` 를 실행한다.
  - 클래스 주석에 남길 것:
    - 별도 빈인 이유: 자기 호출이면 REQUIRES_NEW 가 무시된다.
    - 두 쓰기를 일부러 별도 트랜잭션으로 나눈 이유: KV 저장소나 샤드에는 다중 항목 트랜잭션이 없는 상황을 흉내 낸 것이다. RDB 라면 트랜잭션 하나로 묶는다.
    - 최신 읽기가 REQUIRES_NEW readOnly 인 이유: REPEATABLE READ 스냅샷을 피한다(`ShortUrlFreshReader` 와 같은 이유).
    - 외래 키를 두지 않는 이유.
  - `UrlHasher` 주석: SHA-256 충돌은 무시할 수 있어 인덱스 적중 시 원본 URL 을 다시 비교하지 않는다.
- [ ] **Step 4: 통과 확인** — 위 명령 PASS, 이어서 `:url-shortener:test` 전체 PASS
- [ ] **Step 5: 커밋** — `"feat : URL 해시를 키로 짧은 키를 찾는 url_index 테이블과 UrlIndexStore 를 추가한다"`

---

### Task 2: RangeShortUrlCreator 의 중복 제거 흐름

**Files:**
- Modify: `url-shortener/src/main/java/com/example/urlshortener/RangeShortUrlCreator.java`
- Modify: `url-shortener/src/test/java/com/example/urlshortener/RangeShortUrlCreatorConstructorTest.java` (생성자 인자 추가)
- Test: `url-shortener/src/test/java/com/example/urlshortener/RangeShortUrlCreatorDedupTest.java` (단위, mock)

**Interfaces:**
- Consumes: `UrlHasher.sha256`, `UrlIndexStore.insert`, `UrlIndexStore.findShortKey` (Task 1). 기존 `RangeNumberIssuer.next()`, `ShortUrlInserter.insert(ShortUrl)`, `FeistelPermutation.forShortKey`, `Base62.encodePadded`, `ShortKeyGenerationException`.
- Produces: 생성자 `RangeShortUrlCreator(RangeNumberIssuer issuer, ShortUrlInserter inserter, UrlIndexStore urlIndex, @Value("${shortener.range.feistel-secret}") long feistelSecret, @Value("${shortener.range.max-attempts:5}") int maxAttempts)`

- [ ] **Step 1: 실패하는 테스트 작성** — `RangeShortUrlCreatorDedupTest` (Spring 없음)
  - issuer, inserter, urlIndex 는 mock 이다. `issuer.next()` 는 `0L, 1L, 2L, …` 을 반환한다. 생성기는 `new RangeShortUrlCreator(issuer, inserter, urlIndex, 42L, 5)` 다.
  - 기대 키는 테스트에서 `Base62.encodePadded(FeistelPermutation.forShortKey(42L).permute(n), 7)` 로 계산한다.
  - `returnsIndexedKeyWithoutIssuing` (Review Focus 4): `findShortKey` 가 `Optional.of("abc1234")` 면 반환값은 `"abc1234"` 이고, issuer 와 inserter 와는 상호작용이 없다.
  - `writesShortUrlBeforeIndex`: 인덱스가 비어 있을 때 `InOrder` 로 `inserter.insert(...)` 가 `urlIndex.insert(eq-hash, key)` 보다 먼저 호출된다. 반환값은 번호 0 의 키다.
  - `indexConflictReturnsWinnerKey`: `findShortKey` 가 처음엔 empty, 두 번째엔 `Optional.of("WINNER1")` 이다. `urlIndex.insert` 는 `DuplicateKeyException` 을 던진다. 반환값은 `"WINNER1"` 이다.
  - `indexConflictWithoutWinnerReturnsOwnKey`: 위와 같지만 두 번째 읽기도 empty 다. 반환값은 자기 키(번호 0)다.
  - `indexFailureReturnsOwnKey`: `urlIndex.insert` 가 `DataAccessResourceFailureException` 을 던진다. 예외 없이 자기 키를 반환한다.
  - `shortUrlCollisionSkipsNumberThenIndexes`: inserter 가 첫 호출에서 `DataIntegrityViolationException` 을 던진다. 반환값은 번호 1 의 키이고, `urlIndex.insert` 는 번호 1 의 키로 한 번만 호출된다.
  - `exhaustionWritesNoIndex` (Review Focus 3): inserter 가 매번 `DataIntegrityViolationException` 을 던진다. `ShortKeyGenerationException` 이 나고, `urlIndex.insert` 는 호출되지 않는다.
  - `RangeShortUrlCreatorConstructorTest`: 새 생성자 인자(mock `UrlIndexStore`)를 넣어 기존 검증(0, -1 이면 IAE)을 유지한다.
- [ ] **Step 2: 실패 확인** — `--tests 'com.example.urlshortener.RangeShortUrlCreator*'`. Expected: 컴파일 실패
- [ ] **Step 3: 구현** — 스펙 4절의 흐름을 따른다.
  - `DataIntegrityViolationException` 을 먼저 잡고, 그다음 `DataAccessException` 을 잡는다. 앞의 것이 뒤의 것의 하위 타입이기 때문이다.
  - 메서드 주석: 14절의 순서("가리켜지는 쪽을 먼저 쓴다"), 순서를 반대로 하면 끊긴 인덱스가 남는다는 점, 인덱스 쓰기 실패가 생성을 실패시키지 않는 이유.
  - `create` 에 `@Transactional` 을 붙이지 않는다.
- [ ] **Step 4: 통과 확인** — 위 명령 PASS, 이어서 `:url-shortener:test` 전체를 실행한다.
  - `ShortenApiTest.sameUrlGetsNewKeyEachTime` 을 상속한 `RangeShortenApiTest` 가 실패할 수 있다. range 가 이제 같은 URL 에 같은 키를 주기 때문이다. 그 테스트는 Task 3 에서 오버라이드한다.
  - 이 태스크에서는 `RangeShortenApiTest` 에 `Md5ShortenApiTest` 와 같은 오버라이드를 미리 추가해 전체 스위트를 초록으로 유지한다. 테스트 이름은 `sameUrlGetsNewKeyEachTime`, 단정은 "같은 키"다.
- [ ] **Step 5: 커밋** — `"feat : range 전략이 url_index 로 같은 URL 에 같은 키를 주고 short_url 을 먼저 쓴다"`. `RangeShortenApiTest` 를 바꿨다면 함께 커밋한다.

---

### Task 3: 순서 원칙 증명 테스트와 문서

**Files:**
- Test: `url-shortener/src/test/java/com/example/urlshortener/RangeUrlIndexTest.java` (통합, `shortener.key-strategy=range`)
- Modify: `docs/url-shortener/interview-guide.md` (14절, 21절)

**Interfaces:**
- Consumes: `RangeShortUrlCreator` 생성자(Task 2), `UrlIndexStore`, `UrlHasher` (Task 1), 빈 `RangeNumberIssuer`, `ShortUrlInserter`, `ShortUrlCreator`, `IntegrationTestSupport.clearCaches()`, `mockMvc`, `JdbcTemplate`
  - `RangeNumberIssuer` 빈은 range 컨텍스트에서만 존재한다.

- [ ] **Step 1: 테스트 작성** — `RangeUrlIndexTest extends IntegrationTestSupport`, `@TestPropertySource(properties = "shortener.key-strategy=range")`
  - 헬퍼: `JdbcTemplate` 으로 행 수를 센다.
    - `url_index` 는 `url_hash = ?` 로 센다.
    - `short_url` 은 `original_url = ?` 로 센다. 이 컬럼은 대소문자 무시 collation 이지만 테스트 URL 은 UUID 로 고유하므로 충분하다.
  - `@AfterEach` 에서 테스트 URL 의 두 테이블 행을 지운다.
  - `sameUrlGetsSameKeyWithOneRowEach`: `creator.create(url)` 두 번이 같은 키다. `url_index` 1행, `short_url` 1행이다. 다른 URL 은 다른 키다.
  - `concurrentSameUrlConvergesToOneKey` (Review Focus 5)
    - 16 스레드가 `CountDownLatch` 로 동시에 출발해 같은 새 URL 로 `create` 한다.
    - 반환된 키 집합의 크기가 1이고, `url_index` 는 1행이다.
    - `short_url` 의 그 URL 행을 모두 조회해서, 각 키로 GET 하면 302 이고 Location 이 URL 이다. 고아 행도 포함이다.
    - `future.get(60, SECONDS)` 를 쓴다.
  - `crashBetweenWritesLeavesOnlyOrphanRow`
    - 주입받은 `RangeNumberIssuer`, `ShortUrlInserter` 와 mock `UrlIndexStore` 로 생성기를 `new` 로 조립한다.
    - mock 은 `findShortKey` 가 empty 를 반환하고, `insert` 는 `DataAccessResourceFailureException` 을 던진다.
    - 결과 키 k1 에 대해: `short_url` 행이 있고 `url_index` 행은 없다. GET k1 은 302 다.
    - 이어서 주입받은 정상 `ShortUrlCreator` 로 같은 URL 을 생성하면 k2 를 받는다. k2 ≠ k1 이고, GET k2 는 302 이며, `url_index` 가 k2 를 가리킨다.
  - `danglingIndexBreaksLinkIfOrderWereReversed`
    - 주석: 현재 동작을 고정하는 테스트가 아니라 반대 순서의 위험을 보여 주는 테스트다.
    - `short_url` 에 없는 7자리 키 d 를 고른다. 예: `Base62.encodePadded(FeistelPermutation.SHORT_KEY_SPACE - 1 - 난수, 7)` 로 만들고 `short_url` 에 없는지 확인한다.
    - `url_index` 에 (hash(url), d) 를 직접 넣는다.
    - POST `/api/urls` 로 url 을 보내면 201 이고 `shortKey == d` 다.
    - `clearCaches()` 를 호출한 뒤 GET `/{d}` 는 404 다.
    - 주석: 캐시를 비우기 전에는 POST 의 L2 기록 때문에 302 일 수 있다.
- [ ] **Step 2: 실행** — `--tests 'com.example.urlshortener.RangeUrlIndexTest'`. Expected: PASS
  - 동작은 Task 2 에서 이미 구현됐으므로 이 태스크의 테스트는 바로 통과하는 것이 정상이다.
  - 대신 증명력을 확인한다. `RangeShortUrlCreator` 에서 `urlIndex.insert` 호출을 `inserter.insert` 앞으로 옮기면 어떤 테스트가 실패하는지 본다. 이 변경은 커밋하지 않고 되돌린다.
  - 실패하는 테스트가 없으면 보고서에 그 사실을 적고, `crashBetweenWritesLeavesOnlyOrphanRow` 를 보강할 방법을 제안한다.
- [ ] **Step 3: 문서**
  - `interview-guide.md` 14절 "중복 제거의 쓰기 순서" 아래에 한두 줄을 덧붙인다.
    - DB 한 대 위에서 두 쓰기를 일부러 별도 트랜잭션으로 나눠 구현했다.
    - 두 번째 쓰기 직전 장애를 주입하면 고아 행만 남고 링크가 정상임을 테스트로 확인했다.
    - 끊긴 인덱스를 직접 만들면 404 가 됐다.
    - RDB 라면 트랜잭션 하나로 묶는다.
  - 21절 표에 한 행을 추가한다. 질문은 "본 테이블과 인덱스 중 무엇을 먼저 쓰나?"이고, 답은 위 증거를 근거로 한다.
  - 문체는 문서의 기존 톤을 따른다.
- [ ] **Step 4: 전체 확인** — `:url-shortener:test` 전체 PASS
- [ ] **Step 5: 커밋** — `"test : url_index 쓰기 순서와 동시성을 증명하는 통합 테스트를 추가하고 면접 문서에 반영한다"`
