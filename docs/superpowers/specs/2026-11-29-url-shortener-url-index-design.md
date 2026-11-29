# URL 단축 서비스 url_index 중복 제거와 쓰기 순서 설계

## 의도
- 면접 정리 문서(`docs/url-shortener/interview-guide.md`) 14절의 "중복 제거의 쓰기 순서"를 range 전략에 구현한다. 같은 URL 이 다시 들어오면 `url_index`(URL 해시 → 키)로 기존 키를 돌려준다.
- 목적은 range 와 2단 캐시 작업과 같다. **"가리켜지는 쪽(`short_url`)을 먼저 쓰고, 가리키는 쪽(`url_index`)을 나중에 쓴다"는 원칙을 실패를 주입하는 테스트로 증명**해 면접 경험담으로 쓴다. 증명할 주장은 세 가지다.
  1. **같은 URL 은 같은 키를 받는다**: 순차 요청이든 동시 요청이든 반환되는 키는 하나다.
  2. **두 번째 쓰기 직전에 죽어도 링크는 깨지지 않는다**: 남는 것은 아무도 가리키지 않는 `short_url` 행(고아 행)뿐이다. 그 키도, 이후에 같은 URL 로 만든 키도 모두 정상 리다이렉트된다. 잃는 것은 그 한 번의 중복 제거뿐이다.
  3. **순서를 반대로 했다면 링크가 깨진다**: 인덱스가 존재하지 않는 키를 가리키는 상태(끊긴 인덱스)를 직접 만들면, 같은 URL 로 요청한 사용자가 받은 키는 404 가 된다. 반대 순서의 장애가 사용자에게 보이는 장애라는 것을 실제 동작으로 보여 준다.
- 이전 설계: range `2026-11-23-url-shortener-range-counter-design.md`, 2단 캐시 `2026-11-25-url-shortener-two-level-cache-design.md`

## 목표 / 비목표 / 반대 목표
- 목표
  - range 전략(`shortener.key-strategy=range`)에서 `url_index` 로 중복 제거를 한다.
  - 두 쓰기를 **일부러 별도 트랜잭션**으로 나눠, 여러 항목을 한 트랜잭션으로 묶을 수 없는 KV 저장소(또는 서로 다른 샤드)의 상황을 흉내 낸다.
  - 위 세 가지 주장을 테스트로 증명한다.
  - `interview-guide.md` 14절에 구현 위치와 증거, "RDB 라면 트랜잭션 하나로 묶는다"는 대안을 덧붙인다. 21절 예상 질문에 한 줄을 더한다.
- 비목표
  - counter·random·md5 전략의 중복 제거. md5 는 이미 해시로 중복 제거를 한다.
  - 끊긴 인덱스의 자가 복구(인덱스가 가리키는 키가 실제로 있는지 확인하고 없으면 새로 발급). 사용자 결정으로 제외했다(C안).
  - 고아 행 정리(GC), URL 정규화(`https://a.com` 과 `https://a.com/` 은 다른 URL), 멀티 리전.
- 반대 목표 (동작하더라도 실패로 본다)
  - `url_index` 를 먼저 쓰는 구현. 장애 시 존재하지 않는 키를 가리키는 인덱스가 남는다.
  - 두 쓰기를 한 트랜잭션으로 묶는 구현. 이번 작업이 증명하려는 상황을 지워 버린다.
  - 인덱스 쓰기가 PK 충돌로 실패했을 때 자기 키를 돌려주는 구현. 같은 URL 에 서로 다른 키가 돌아가 중복 제거가 깨진다.
  - 인덱스 쓰기의 장애가 사용자 요청을 실패시키는 구현. `short_url` 은 이미 커밋되어 링크가 정상이므로, 중복 제거 실패 때문에 생성을 실패시키면 안 된다.

## 접근 방식 검토
- 무엇을 보여 줄지 (사용자 결정: A안)
  - **A (채택)**: 두 쓰기를 별도 트랜잭션으로 나누고, 실패를 주입해 고아 행만 남는다는 것을 증명한다.
  - B: 트랜잭션 하나로 묶는다. RDB 에서는 정답이지만, 순서 원칙을 증명할 수 없다. 면접 답변과 문서에는 이 대안을 명시한다.
  - C: A + 조회 시 자가 복구. A 가 끝난 뒤 필요하면 덧붙인다.
- 구현 위치 (사용자 결정: ①)
  - **① `RangeShortUrlCreator` 안에 넣기 (채택)**: 14절의 순서가 메서드 하나에 드러나고, 범위가 range 하나라 작다.
  - ② 모든 전략을 감싸는 데코레이터: counter 처럼 INSERT 뒤에 키가 정해지는 전략이 있어 공통으로 감싸기 까다롭고, 지금 필요하지 않다.

## 구성 요소

### 1. `url_index` 테이블
```sql
CREATE TABLE IF NOT EXISTS url_index (
    url_hash   BINARY(32)  NOT NULL PRIMARY KEY,
    short_key  VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL
);
```
- `url_hash` 는 원본 URL 을 UTF-8 로 바꾼 뒤 SHA-256 으로 구한 32바이트다. 2048자 URL 을 그대로 키로 쓰면 MySQL 인덱스 길이 한도(3072바이트)를 넘으므로 해시를 키로 쓴다.
- PK 가 곧 조건부 쓰기다. KV 저장소의 `attribute_not_exists` 와 같은 역할이다.
- `short_key` 에 외래 키를 걸지 않는다. 외래 키가 있으면 끊긴 인덱스를 만들 수 없어 주장 3을 보여 줄 수 없고, KV 저장소에도 외래 키는 없다.

### 2. `UrlHasher`
- `byte[] sha256(String url)`. URL 을 UTF-8 로 바꿔 SHA-256 을 구한다. SHA-256 충돌은 무시할 수 있으므로 인덱스 적중 시 원본 URL 을 다시 비교하지 않는다(이유를 주석에 남긴다).

### 3. 인덱스 읽기와 쓰기 (별도 빈)
- `UrlIndexWriter.insert(byte[] urlHash, String shortKey)`: `@Transactional(propagation = REQUIRES_NEW)`. PK 충돌이면 `DataIntegrityViolationException` 이 호출자에게 그대로 올라간다.
- 최신 읽기 `findShortKey(byte[] urlHash): Optional<String>`: `@Transactional(propagation = REQUIRES_NEW, readOnly = true)`. PK 충돌 뒤 상대의 키를 읽을 때 쓴다. 바깥 트랜잭션의 REPEATABLE READ 스냅샷을 피하는 이유는 `ShortUrlFreshReader` 와 같다.
- 첫 조회(인덱스에 이미 있는가)도 같은 최신 읽기를 써도 된다. 구현자 판단에 맡긴다.
- 별도 빈인 이유(자기 호출이면 REQUIRES_NEW 가 무시됨)와 **"두 쓰기를 일부러 별도 트랜잭션으로 나눈다. KV 저장소의 다중 항목 트랜잭션 부재를 흉내 낸 것이고, RDB 라면 트랜잭션 하나로 묶었을 것"**을 클래스 주석에 남긴다.
- 엔티티와 리포지토리(JPA)로 할지 `JdbcTemplate` 으로 할지는 구현자에게 맡긴다.

### 4. `RangeShortUrlCreator.create(url)` 흐름
1. `hash = sha256(url)`
2. 인덱스에서 hash 를 조회한다. 있으면 그 키를 반환한다(중복 제거).
3. 없으면 기존 방식대로 키를 발급하고 `short_url` 을 쓴다(`ShortUrlInserter`, UNIQUE 위반이면 다음 번호, 최대 `max-attempts` 회). **가리켜지는 쪽을 먼저 쓴다.**
4. `UrlIndexWriter.insert(hash, key)` 를 호출한다.
   - 성공하면 key 를 반환한다.
   - PK 충돌(`DataIntegrityViolationException`)이면 같은 URL 이 동시에 들어와 상대가 먼저 인덱스를 썼다는 뜻이다. 최신 읽기로 상대의 키를 읽어 **그 키를 반환한다.** 방금 쓴 `short_url` 은 고아 행으로 남는다.
   - 최신 읽기가 빈 값이면(이론상 거의 없음) 자기 키를 반환하고 warn 로그를 남긴다.
   - 그 밖의 오류(DB 장애 등)면 warn 로그를 남기고 **자기 키를 반환한다.** `short_url` 은 이미 커밋되어 링크는 정상이고, 잃는 것은 이번 한 번의 중복 제거뿐이다(반대 목표 4).
- 메서드 주석에 14절의 순서와 "순서를 반대로 하면 끊긴 인덱스가 남는다"를 남긴다.
- `create` 에는 지금처럼 `@Transactional` 을 붙이지 않는다.

### 5. 다른 계층과의 관계
- `ShortUrlService.shorten` 은 생성기가 돌려준 키로 `recordCreated(key, url)` 를 호출한다. 중복 제거로 기존 키를 돌려준 경우에도 같은 값을 다시 쓸 뿐이라 문제없다.
- 끊긴 인덱스 상태에서는 `recordCreated` 가 L2 에 존재하지 않는 키를 "있음"으로 쓸 수 있다. 주장 3의 테스트는 이 점까지 포함해 사용자에게 무엇이 보이는지 확인한다(아래 테스트 3 참고).

## 테스트 (증명할 주장별)
공유 싱글톤 컨테이너를 쓰므로, 테스트마다 고유한 URL 을 쓰고 직접 넣은 `url_index` 행과 `short_url` 행은 정리한다.

1. **같은 URL 은 같은 키를 받는다** (range 전략 통합 테스트)
   - 같은 URL 로 두 번 생성하면 같은 키이고, `url_index` 행은 1개, `short_url` 행도 1개다.
   - 다른 URL 은 다른 키를 받는다.
   - **동시성**: 같은 새 URL 로 16 스레드가 동시에 생성하면 반환된 키의 종류가 정확히 1개이고, `url_index` 행은 1개다. `short_url` 행은 1개 이상일 수 있다(고아 행). 고아 행을 포함해 모든 `short_url` 키가 GET 으로 정상 302 다.
2. **두 번째 쓰기 직전에 죽어도 링크는 깨지지 않는다**
   - `UrlIndexWriter` 자리에 예외를 던지는 가짜를 넣고 생성기를 `new` 로 조립한다(서버가 두 쓰기 사이에서 죽은 상황).
   - 생성은 키를 반환하고 예외를 던지지 않는다. 그 키의 `short_url` 행은 있고, `url_index` 행은 없다.
   - 그 키로 GET 하면 302 다.
   - 정상 생성기로 같은 URL 을 다시 생성하면 **다른 키**를 받는다(중복 제거를 한 번 잃음). 그 키도 302 이고, 이번에는 `url_index` 가 생긴다.
3. **반대 순서였다면 링크가 깨진다**
   - `url_index` 에 존재하지 않는 키(`short_url` 에 없는 7자리 키)를 가리키는 행을 직접 넣는다. 역순으로 쓰다가 두 번째 쓰기 직전에 죽은 상태다.
   - 같은 URL 로 POST 하면 201 과 함께 그 키를 받는다.
   - 그 키로 GET 하면, 캐시를 비운 상태에서 **404** 다. 이 테스트의 이름과 주석은 "현재 동작을 고정하는 테스트가 아니라 반대 순서의 위험을 보여 주는 테스트"라는 점이 드러나게 짓는다.
   - 같은 POST 가 L2 에 그 키를 "있음"으로 썼다면 캐시를 비우기 전의 GET 은 302 일 수 있다. 테스트는 캐시를 비운 뒤의 결과(DB 기준)를 단정하고, 이 차이를 주석으로 남긴다.
4. **인덱스 쓰기 PK 충돌 시 상대 키를 반환한다** (결정적 재현)
   - 인덱스 조회는 "없음", 인덱스 쓰기는 PK 충돌을 내고, 최신 읽기는 상대 키를 돌려주도록 가짜를 조립한다(경쟁을 결정적으로 재현). `create` 는 상대 키를 반환한다.
5. **기존 동작 유지**: `RangeStrategyTest`, `RangeShortenApiTest`, `RangeRedirectApiTest` 와 전체 테스트가 그대로 통과한다.
   - 단, `ShortenApiTest.sameUrlGetsNewKeyEachTime` 은 range 에서 반대 동작(같은 키)이 된다. `Md5ShortenApiTest` 처럼 `RangeShortenApiTest` 에서 오버라이드한다.
   - 기존 range 테스트 중 같은 URL 을 여러 번 생성해 서로 다른 키를 기대하는 곳이 있으면 URL 을 고유하게 바꾼다.

## 면접 경험담으로 연결
| 면접 질문 | 테스트로 남는 증거 |
|---|---|
| 본 테이블과 인덱스 중 무엇을 먼저 쓰나? | 두 번째 쓰기 직전 장애 테스트: 고아 행만 남고 링크는 정상 |
| 순서를 반대로 하면? | 끊긴 인덱스 테스트: 같은 URL 사용자가 받은 키가 404 |
| 같은 URL 이 동시에 들어오면? | 16 스레드 동시성 테스트: 키 1종, 인덱스 1행, 고아 행도 정상 동작 |
| RDB 인데 왜 트랜잭션으로 안 묶었나? | KV·샤드의 다중 항목 트랜잭션 부재를 흉내 낸 것. RDB 라면 트랜잭션 하나로 묶는다 |
| 고아 행은 어떻게 하나? | 아무도 가리키지 않을 뿐 정상 링크다. 비용은 저장 공간뿐이고, 필요하면 배치로 정리한다 |

## 구현자에게 맡기는 것
- 인덱스 접근을 JPA 엔티티로 할지 `JdbcTemplate` 으로 할지, 클래스 이름과 배치.
- 첫 조회에도 최신 읽기(REQUIRES_NEW readOnly)를 쓸지.
- 테스트 클래스 구성. 단, `@Nested` 와 `@TestPropertySource`/`@MockitoBean` 조합은 동작하지 않았으므로 최상위 클래스로 나눈다. 가짜 주입은 생성기를 `new` 로 조립하는 방식을 우선한다.
- Gradle 은 `JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home` 으로 실행한다.
