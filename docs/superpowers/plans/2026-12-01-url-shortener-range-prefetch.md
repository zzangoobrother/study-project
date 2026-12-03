# URL 단축 range 다음 범위 미리 받기 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `RangeNumberIssuer` 가 현재 범위를 80% 쓰면 다음 범위를 백그라운드에서 미리 받게 하고, 경계에서 멈추지 않음·할당기 장애 시 버팀·중복 없음을 테스트로 증명한다.

**Architecture:** `next()` 는 문턱을 넘으면 `CompletableFuture.supplyAsync(allocator::allocate, executor)` 로 다음 범위를 요청하고 즉시 번호를 돌려준다. 바닥에서는 받아 둔 범위로 바꾸거나, 진행 중이면 기다리고, 실패·부재면 직접 할당한다. 실행기는 생성자로 주입해 테스트에서 수동 실행기로 결정적으로 제어한다.

**Tech Stack:** Java 21, Spring Boot 3.5.4, JUnit 5, AssertJ, Mockito, Testcontainers(싱글톤 MySQL + Redis)

**Spec:** `docs/superpowers/specs/2026-12-01-url-shortener-range-prefetch-design.md`

## Global Constraints
- 주석, 커밋 메시지, 문서는 한국어. 커밋 형식 `feat : …` / `test : …` / `docs : …`(콜론 앞 공백), 끝에 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Gradle 은 반드시 `JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home` 으로 실행: `cd /Users/choeseongang/IdeaProjects/study-project && JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home ./gradlew :url-shortener:test --tests '<패턴>'`
- Docker 가 꺼져 있으면 직접 켜지 말고 보고한다.
- `git add` 는 이 계획의 파일만. `gradlew`, `*.hprof`, `.superpowers/` 등 무관한 파일 금지. push 하지 않는다.
- 패키지 `com.example.urlshortener`, package-private 기본.
- 설정 `shortener.range.prefetch-at` 기본 0.8, 0 초과 1 이하(아니면 `IllegalArgumentException`).
- 반대 목표: 미리 받기 동시 2개 이상 금지 / 진행 중인데 바닥에서 따로 할당 금지 / 미리 받기 실패를 요청에 전파 금지 / 중복 발급 금지.
- 테스트는 `sleep` 으로 타이밍을 맞추지 않는다. 수동 실행기로 결정적으로 만든다(대기 상태 확인을 위한 짧은 폴링은 허용).
- `@Nested` 와 `@TestPropertySource`/`@MockitoBean` 조합 금지.

## Review Focus
1. 블록 크기 1(`RangeExhaustionTest`)처럼 첫 번호에서 바로 문턱을 넘는 경우에도 동작해야 하고, 미리 받기의 소진 예외가 요청에 드러나지 않아야 한다. → Task 2
2. 미리 받기가 완료되는 순간과 범위 교체가 겹쳐도 번호가 중복되거나 건너뛰지 않아야 한다(범위 내 연속성). → Task 1 (`prefetchedRangeIsUsedExactlyOnce`)
3. 바닥에서 기다린 미리 받기가 실패로 끝나면 직접 할당으로 넘어가야 하고, 그것도 실패하면 503 이고 다음 호출에서 다시 시도할 수 있어야 한다. → Task 1
4. 실행기가 작업을 거부(`RejectedExecutionException`, 예: 종료 중)해도 요청은 실패하지 않아야 한다. → Task 1
5. 미리 받은 범위를 가진 채 폐기된 발급기의 두 범위 모두가 다시 발급되지 않아야 한다. → Task 2

---

### Task 1: RangeNumberIssuer 미리 받기

**Files:**
- Modify: `url-shortener/src/main/java/com/example/urlshortener/RangeNumberIssuer.java`
- Create: `url-shortener/src/main/java/com/example/urlshortener/RangePrefetchConfig.java` (실행기 빈)
- Modify: `url-shortener/src/main/resources/application.yml` (`shortener.range.prefetch-at: 0.8`)
- Modify: `url-shortener/src/test/java/com/example/urlshortener/RangeNumberIssuerUnitTest.java` (새 생성자로 갱신 + 새 테스트)
- Modify: `url-shortener/src/test/java/com/example/urlshortener/RangeNumberIssuerTest.java` (생성자 호출만 갱신, 동작 변경 없음)
- Create: `url-shortener/src/test/java/com/example/urlshortener/ManualExecutor.java` (테스트 도구)

**Interfaces:**
- Produces:
  - `RangeNumberIssuer(KeyRangeAllocator allocator, @Qualifier("rangePrefetchExecutor") Executor prefetchExecutor, @Value("${shortener.range.prefetch-at:0.8}") double prefetchAt)` — 유일한 생성자. 범위 밖 prefetchAt 은 `IllegalArgumentException`.
  - `synchronized long next()` (기존 시그니처 유지)
  - `RangePrefetchConfig`: `@Configuration`, `@Bean(name = "rangePrefetchExecutor", destroyMethod = "shutdown") ExecutorService rangePrefetchExecutor()` — 단일 데몬 스레드, 스레드 이름에 `range-prefetch` 포함, `@ConditionalOnProperty(name = "shortener.key-strategy", havingValue = "range")`.
  - 테스트 도구 `ManualExecutor implements Executor`: `execute` 는 큐에 쌓기만, `int pending()`, `void runNext()`, `void runAll()`.
  - 통합 테스트용 생성은 `new RangeNumberIssuer(allocator, Executors.newSingleThreadExecutor(), 0.8)` 처럼 직접 만든다(테스트 종료 시 shutdown).

- [ ] **Step 1: 실패하는 테스트 작성** — `RangeNumberIssuerUnitTest` (mock `KeyRangeAllocator`, 블록 10, prefetchAt 0.8)
  - 기존 두 테스트는 즉시 실행기(`Runnable::run`)와 prefetchAt 1.0 으로 새 생성자를 써서 의미를 유지한다.
  - `noAllocationOnRequestPathWhenPrefetched`: `ManualExecutor`. `allocate()` 는 [0,10) → [10,20). 8번 `next()` 뒤 `pending() == 1`, `verify(allocator, times(1)).allocate()`. `runAll()` 뒤 `times(2)`. 9·10번째는 8·9, 11번째는 10 이고 그동안 `times(2)` 유지.
  - `waitsForInFlightPrefetchInsteadOfAllocatingAgain`: `ManualExecutor`, 작업을 실행하지 않고 10개 발급. 다른 스레드에서 11번째 `next()` 시작 → 그 스레드 상태가 `WAITING` 또는 `TIMED_WAITING` 이 될 때까지 짧게 폴링(최대 5초) → `runAll()` → 그 스레드 결과는 10, `verify(allocator, times(2)).allocate()`.
  - `failedPrefetchFallsBackToSyncAllocation`: 즉시 실행기. 할당기는 `AtomicBoolean down` 이 true 면 `ShortKeyGenerationException.exhausted()`, false 면 다음 범위([0,10) 다음 [100,110))를 준다. 첫 `next()`(0) 뒤 `down=true`, 2~10번째 발급이 모두 예외 없이 1~9. `down=false` 후 11번째는 100.
  - `survivesAllocatorOutageUntilBufferedNumbersRunOut`: 즉시 실행기. [0,10) → [10,20) → 이후 항상 `ShortKeyGenerationException`. 0~19 의 20개 발급 성공, 21번째는 `ShortKeyGenerationException`. 주석: 미리 받기가 없으면 11번째에서 실패했다.
  - `survivesOutageWithPrefetchedRangeThenRetriesAfterRecovery` (Review Focus 3): 위 상황 이후 할당기가 [200,210) 을 주도록 바뀌면 다음 `next()` 는 200.
  - `onlyOnePrefetchInFlight`: `ManualExecutor`, 9번 발급해도 `pending() == 1`. 그 작업을 실패시키는 경우(할당기가 예외)에는 `runAll()` 뒤 다음 발급에서 `pending() == 1` 로 다시 하나 시작.
  - `prefetchedRangeIsUsedExactlyOnce` (Review Focus 2): 즉시 실행기, 블록 10짜리 범위 3개를 받으며 30개 발급 → 결과가 0..29 순서 그대로(중복·건너뜀 없음), `allocate()` 는 정확히 4회(첫 직접 할당 1 + 각 범위 문턱의 미리 받기 3; 할당기는 [0,10)→[10,20)→[20,30)→[30,40)).
  - `rejectedPrefetchDoesNotFailRequest` (Review Focus 4): 실행기가 항상 `RejectedExecutionException` 을 던진다. 블록 [0,10) → [10,20). 10개 발급 성공, 11번째는 직접 할당으로 10.
  - `rejectsInvalidPrefetchAt`: 0, -0.1, 1.1 이면 `IllegalArgumentException`.
- [ ] **Step 2: 실패 확인** — `--tests 'com.example.urlshortener.RangeNumberIssuerUnitTest'`. Expected: 컴파일 실패(새 생성자 없음)
- [ ] **Step 3: 구현** — 스펙 3절의 `next()` 순서를 따른다. 미리 받기 상태는 `CompletableFuture<NumberRange>` 필드 하나. 시작 시 `supplyAsync` 가 `RejectedExecutionException` 을 던지면 warn 후 무시. 실패한 future 는 다음 문턱 검사 때 새로 시작할 수 있도록 비운다. 바닥에서 진행 중이면 `join()` 으로 기다리고, 실패면 직접 `allocate()`. 클래스 주석에 스펙의 낭비 수치(재시작 시 최대 블록 2개, 10년 약 1.4%)와 "바닥에서 기다리는 동안 synchronized 로 다른 요청도 기다린다, 정상이면 남은 20% 를 쓰는 동안 끝나 있다"를 남긴다. `RangeNumberIssuerTest` 의 생성자 호출을 새 생성자로 바꾼다(실제 단일 스레드 실행기, 0.8; 각 테스트에서 실행기를 shutdown).
- [ ] **Step 4: 통과 확인** — 위 명령 PASS, 이어서 `:url-shortener:test` 전체 PASS.
- [ ] **Step 5: 커밋** — `"feat : 범위를 80% 쓰면 다음 범위를 백그라운드로 미리 받는 RangeNumberIssuer 를 만든다"`

---

### Task 2: 통합 증명과 문서

**Files:**
- Modify: `url-shortener/src/test/java/com/example/urlshortener/RangeNumberIssuerTest.java` (새 재시작 테스트)
- Modify: `url-shortener/src/test/java/com/example/urlshortener/RangeExhaustionTest.java` (필요 시 확인 단정·주석)
- Modify: `url-shortener/src/test/java/com/example/urlshortener/RangeStrategyTest.java` (주석만)
- Modify: `docs/url-shortener/interview-guide.md` (18절, 21절)

**Interfaces:**
- Consumes: Task 1 의 `RangeNumberIssuer(KeyRangeAllocator, Executor, double)`, 기존 `KeyRangeAllocator`(블록 10 설정), `JdbcTemplate`.

- [ ] **Step 1: 테스트 작성**
  - `RangeNumberIssuerTest.restartDiscardsPrefetchedRangeToo` (Review Focus 5): 실제 단일 스레드 실행기. 발급기 A 가 9개 발급(첫 값 a0). 미리 받기가 끝날 때까지 기다린다(`key_range.next_start` 가 a0 + 20 이상이 될 때까지 짧게 폴링, 최대 5초). A 를 버리고 새 발급기 B 의 첫 번호가 a0 + 20 이상. B 와 C 로 50개씩 발급한 번호 중 [a0+9, a0+20) 에 드는 값이 없다.
  - 기존 `issuersOnManyServersNeverIssueTheSameNumber` 가 미리 받기를 켠 채로 중복 0 임을 그대로 확인한다(Task 1 에서 생성자만 바뀜). 미리 받기가 실제로 켜져 있다는 점을 주석으로 남긴다.
  - `RangeExhaustionTest` (Review Focus 1): 블록 1 이라 첫 번호 직후 문턱을 넘어 미리 받기가 소진 예외로 끝날 수 있다. 기대한 503 외의 오류가 나지 않는지 확인하고, 이 상황을 주석으로 남긴다. 테스트가 이미 통과하면 주석만 추가한다.
  - `RangeStrategyTest`: `next_start` 전후 비교가 비동기 미리 받기 때문에 건너뛸 수 있다는 주석을 `assumeTrue` 옆에 남긴다.
- [ ] **Step 2: 실행** — `--tests 'com.example.urlshortener.Range*'`. Expected: PASS. 증명력 확인: `RangeNumberIssuer` 에서 미리 받기 시작 코드를 주석 처리하면 어떤 테스트가 실패하는지 확인하고(되돌림, 커밋 안 함) 보고서에 기록한다.
- [ ] **Step 3: 문서** — `interview-guide.md`
  - 18절: 재시작 낭비 문장의 수치를 "범위만 버리면 약 0.7%, 미리 받은 범위까지 최대 블록 2개를 버리면 약 1.4%"로 고친다. 미리 받기 한 줄(80% 문턱, 경계에서 멈추지 않음, 할당기 장애 시 버티는 시간 = (남은 번호 + 미리 받은 범위) ÷ 서버당 초당 생성 수, 블록 크기가 버티는 시간과 낭비를 맞바꿈)을 추가하고, 증명 표에 한 행(할당기 장애 시 블록 10 기준 11번째가 아니라 21번째에서 503)을 넣는다.
  - 21절: "카운터 저장소가 죽으면?" 행을 하나 추가한다. 기존 문체를 따른다.
- [ ] **Step 4: 전체 확인** — `:url-shortener:test` 전체 PASS
- [ ] **Step 5: 커밋** — `"test : 미리 받은 범위까지 버리는 재시작과 장애 버팀을 확인하고 면접 문서에 반영한다"`
