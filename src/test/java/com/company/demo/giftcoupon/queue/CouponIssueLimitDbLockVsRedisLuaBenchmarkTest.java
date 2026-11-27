package com.company.demo.giftcoupon.queue;

import ch.qos.logback.classic.Level;
import com.company.demo.common.constant.RedisKey;
import com.company.demo.common.response.error.ErrorCode;
import com.company.demo.giftcoupon.batch.queue.CouponRequestRedisQueue;
import com.company.demo.giftcoupon.exception.CouponIssueException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 발급 수량 제한(재고 100개)을 "DB 트랜잭션만으로" 제어할 때와 "Redis + Lua(현재 코드)"로 제어할 때의
 * 처리량 / 응답 지연을 같은 동시 부하에서 비교한다.
 *
 * <h3>비교 대상</h3>
 * <ol>
 *   <li><b>DB 비관적 락</b>: 한 트랜잭션 안에서
 *       {@code SELECT issued_count, total_capacity ... FOR UPDATE} → 한도 확인 → 쿠폰 INSERT → issued_count + 1.
 *       ({@code CouponMetadata.issuedCount / totalCapacity} 를 DB 로 관리한다고 가정한 구현)</li>
 *   <li><b>Redis + Lua (현재 코드)</b>: {@link CouponRequestRedisQueue#tryPush} 를 그대로 호출한다.
 *       DB 저장은 배치가 요청 경로 밖에서 나중에 한다.</li>
 * </ol>
 *
 * <h3>왜 DB 방식이 느려지는가</h3>
 * 재고 행(promotion_id 1개)은 하나뿐이라 모든 요청이 같은 행 락을 잡으려고 줄을 선다.
 * 앞 트랜잭션이 commit 할 때까지 뒤 요청은 락 대기 상태로 DB 커넥션을 붙잡고 있으므로,
 * 커넥션 풀 대기까지 연쇄적으로 늘어난다. 재고가 바닥난 뒤의 "거절" 요청도 락을 잡아야 한도를 확인할 수 있어서
 * 똑같이 줄을 선다.
 *
 * <h3>측정 값</h3>
 * 처리량(요청/s), 응답 지연 p50/p95/p99/max, 요청당 커넥션 풀 대기와 락 대기(잠금 쿼리 소요 시간),
 * MySQL {@code Innodb_row_lock_waits / Innodb_row_lock_time} 증가분.
 *
 * <h3>부하 조건 (두 방식 공통)</h3>
 * 부하는 "계획된 출발 시각" 으로 정의한다. 요청마다 계획 출발 시각을 {@code 시작 시각 + [0, 1s) 안의 무작위 값} 으로 정한다
 * (균등 간격이 아니라 몰리는 구간과 빈 구간이 생긴다, 평균 초당 1,000건). 시드를 고정하므로
 * 이 일정은 두 방식이 완전히 같다. 요청 스레드 1,000개를 미리 띄워 둔 뒤 각자 자기 계획 시각까지
 * {@code parkNanos} 로 잠들었다가 깨어나 요청을 보낸다. ({@code CountDownLatch} 는 깨우는 일이 연쇄적으로
 * 전달돼 1,000개가 다 출발하는 데 10ms 이상 걸린다.)
 * <p><b>응답 지연은 실제 출발 시각이 아니라 계획 출발 시각부터 잰다.</b> 한 JVM 에서는 먼저 깨어난 스레드가
 * JDBC/Redis 호출에 CPU 를 쓰기 때문에 뒤 스레드가 늦게 출발하고, 얼마나 늦는지는 방식마다 다르다
 * (예전 1ms 일정 실측: 첫 출발 후 1ms 안에 출발한 요청이 DB 비관적 락 360건, Redis + Lua 124건). 실제 출발 시각부터 재면 늦게 출발한 방식일수록
 * 부하가 느슨하게 걸린 것처럼 유리해진다. 계획 시각부터 재면 출발이 늦어진 시간도 그 방식의 지연에 포함되므로
 * 두 방식이 같은 부하 조건에서 비교된다 (coordinated omission 보정). 처리량도 같은 시작 시각부터 잰다.
 * 계획 대비 실제 출발 지연(p50 / max)은 참고용으로 리포트에 남긴다.</p>
 * <p>처리량은 도착률(초당 1,000건)을 넘을 수 없다. 처리 능력이 도착률보다 높은 방식(Redis + Lua)은 약 1,000 req/s 에서
 * 멈추므로, 그 방식은 처리량보다 응답 지연으로 비교하는 게 맞다.</p>
 *
 * <p>사전 조건: {@code docker compose -f docker-compose.test.yml up -d --wait} 로 MySQL(localhost:3307)과
 * Redis(localhost:6379)를 띄운다. 다른 MySQL 을 쓰려면 BENCH_MYSQL_URL / BENCH_MYSQL_USER / BENCH_MYSQL_PASSWORD
 * 환경변수로 바꾼다. 둘 중 하나라도 없으면 skip 된다. 테스트 전용 테이블 {@code bench_coupon_stock / bench_coupon_issue} 를 만들고
 * 끝나면 삭제하므로 애플리케이션 테이블은 건드리지 않는다.</p>
 *
 * 결과 표는 로그와 {@code build/reports/issue-limit/db-lock-vs-redis-lua.md} 에 남는다.
 */
@Slf4j
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("발급 수량 제한: DB 트랜잭션 락 vs Redis + Lua 처리량/지연 비교 (재고 100개)")
class CouponIssueLimitDbLockVsRedisLuaBenchmarkTest {

    // ── 환경 (기본값은 docker-compose.test.yml) ──
    private static final String MYSQL_URL = env("BENCH_MYSQL_URL",
            "jdbc:mysql://localhost:3307/outbox?rewriteBatchedStatements=true&allowPublicKeyRetrieval=true&useSSL=false");
    private static final String MYSQL_USER = env("BENCH_MYSQL_USER", "root");
    private static final String MYSQL_PASSWORD = env("BENCH_MYSQL_PASSWORD", "4922677");
    private static final String REDIS_HOST = "localhost";
    private static final int REDIS_PORT = 6379;

    private static String env(String name, String defaultValue) {
        String v = System.getenv(name);
        return (v == null || v.isBlank()) ? defaultValue : v;
    }

    // ── 시나리오 ──
    private static final int STOCK = 100;                         // 발급 한도
    private static final long PROMOTION_ID = 1L;
    private static final int REQUESTS = 1000;                     // 동시에 들어오는 요청 수
    private static final long BURST_WINDOW_NANOS = 1_000_000_000L; // 요청 1,000건의 계획 출발 일정 폭 (1s, 두 방식 공통)
    private static final long SCHEDULE_SEED = 20261127L;          // 무작위 출발 일정 시드 (고정 → 두 방식·매 실행 같은 일정)
    private static final long START_DELAY_NANOS = 200_000_000L;   // 스레드 준비 후 공통 시작 시각까지의 여유
    private static final int DB_POOL_SIZE = 20;                   // HikariCP 커넥션 풀 크기
    private static final int MEASURED_REPEATS = 3;                // 3회 측정 후 처리량 기준 중앙값
    private static final Path REPORT_FILE = Path.of("build", "reports", "issue-limit", "db-lock-vs-redis-lua.md");

    private HikariDataSource dataSource;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private LettuceConnectionFactory redisConnectionFactory;
    private RedisTemplate<String, String> redisTemplate;
    private CouponRequestRedisQueue redisQueue;
    private Level originalRootLevel;

    enum Strategy {
        DB_PESSIMISTIC_LOCK("DB 비관적 락 (SELECT FOR UPDATE)", "DB 비관적 락"),
        REDIS_LUA("Redis + Lua (현재 코드)", "Redis + Lua");

        final String label;
        final String shortLabel; // 리포트 표 컬럼용

        Strategy(String label, String shortLabel) {
            this.label = label;
            this.shortLabel = shortLabel;
        }

        boolean usesDbLock() {
            return this != REDIS_LUA;
        }
    }

    enum Outcome { ISSUED, SOLD_OUT, ERROR }

    // ───────────────────────── 준비 / 정리 ─────────────────────────

    @BeforeAll
    void setUp() {
        // Spring Boot 없이 실행되므로 logback 기본값(DEBUG)이 적용된다. Hikari/Lettuce DEBUG 로그가 측정을 왜곡하지 않게 낮춘다.
        ch.qos.logback.classic.Logger root =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        originalRootLevel = root.getLevel();
        root.setLevel(Level.WARN);
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(getClass())).setLevel(Level.INFO);

        connectMySql();
        connectRedis();
        createTables();

        // JIT / 커넥션 워밍업 (측정 제외)
        for (int i = 0; i < 3; i++) {
            for (Strategy s : Strategy.values()) runOnce(s, REQUESTS);
        }
    }

    private void connectMySql() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(MYSQL_URL);
        config.setUsername(MYSQL_USER);
        config.setPassword(MYSQL_PASSWORD);
        config.setMaximumPoolSize(DB_POOL_SIZE);
        config.setMinimumIdle(DB_POOL_SIZE);
        config.setConnectionTimeout(60_000);
        config.setInitializationFailTimeout(3_000);
        try {
            dataSource = new HikariDataSource(config);
        } catch (Exception e) {
            assumeTrue(false, "MySQL(" + MYSQL_URL + ")에 연결할 수 없어 skip 합니다: " + e.getMessage());
        }
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    private void connectRedis() {
        redisConnectionFactory = new LettuceConnectionFactory(REDIS_HOST, REDIS_PORT);
        redisConnectionFactory.afterPropertiesSet();
        try (RedisConnection conn = redisConnectionFactory.getConnection()) {
            conn.ping();
        } catch (Exception e) {
            redisConnectionFactory.destroy();
            assumeTrue(false, "Redis(" + REDIS_HOST + ":" + REDIS_PORT + ")에 연결할 수 없어 skip 합니다.");
        }
        redisTemplate = new RedisTemplate<>();
        redisTemplate.setConnectionFactory(redisConnectionFactory);
        redisTemplate.setKeySerializer(new StringRedisSerializer());
        redisTemplate.setValueSerializer(new StringRedisSerializer());
        redisTemplate.afterPropertiesSet();

        redisQueue = new CouponRequestRedisQueue(redisTemplate);
        redisQueue.initScript();
    }

    private void createTables() {
        // CouponMetadata(total_capacity, issued_count) 와 같은 구조의 재고 행 + 발급 내역(유저당 1장)
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS bench_coupon_stock (
                    promotion_id   BIGINT PRIMARY KEY,
                    total_capacity BIGINT NOT NULL,
                    issued_count   BIGINT NOT NULL
                ) ENGINE=InnoDB""");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS bench_coupon_issue (
                    id           BIGINT AUTO_INCREMENT PRIMARY KEY,
                    user_id      BIGINT NOT NULL,
                    promotion_id BIGINT NOT NULL,
                    issued_at    DATETIME(6) NOT NULL,
                    UNIQUE KEY uk_bench_user_promotion (user_id, promotion_id)
                ) ENGINE=InnoDB""");
    }

    @AfterAll
    void tearDown() {
        if (jdbc != null) {
            jdbc.execute("DROP TABLE IF EXISTS bench_coupon_issue");
            jdbc.execute("DROP TABLE IF EXISTS bench_coupon_stock");
        }
        if (redisTemplate != null) resetRedis();
        if (dataSource != null) dataSource.close();
        if (redisConnectionFactory != null) redisConnectionFactory.destroy();
        if (originalRootLevel != null) {
            ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME))
                    .setLevel(originalRootLevel);
        }
    }

    private void reset() {
        jdbc.execute("TRUNCATE TABLE bench_coupon_issue");
        jdbc.update("DELETE FROM bench_coupon_stock");
        jdbc.update("INSERT INTO bench_coupon_stock (promotion_id, total_capacity, issued_count) VALUES (?, ?, 0)",
                PROMOTION_ID, STOCK);
        resetRedis();
    }

    private void resetRedis() {
        redisTemplate.delete(RedisKey.COUPON_REQUEST_QUEUE_KEY);
        redisTemplate.delete(RedisKey.COUPON_TOTAL_COUNT_KEY);
        Set<String> guards = redisTemplate.keys(RedisKey.COUPON_USER_GUARD_PREFIX + "*");
        if (guards != null && !guards.isEmpty()) redisTemplate.delete(guards);
    }

    // ───────────────────────── 테스트 ─────────────────────────

    @Test
    @DisplayName("재고 100개에 1s 동안 1,000건 병렬 요청: 두 방식 모두 정확히 100장, DB 락 방식은 락 대기로 처리량↓ 지연↑")
    void compareDbLockAndRedisLua() {
        Map<Strategy, RunResult> results = new LinkedHashMap<>();
        for (Strategy s : Strategy.values()) results.put(s, measure(s, REQUESTS));
        report(results);

        for (RunResult r : results.values()) {
            // 정합성: 어떤 방식이든 한도를 넘지 않고, 실패 없이 요청이 모두 처리된다
            assertThat(r.issued).as("%s 발급 수", r.strategy.label).isEqualTo(Math.min(REQUESTS, STOCK));
            assertThat(r.issued + r.soldOut).as("%s 처리 수", r.strategy.label).isEqualTo(REQUESTS);
            assertThat(r.errors).as("%s 에러", r.strategy.label).isZero();
            assertThat(r.persistedInDb).as("%s DB 반영", r.strategy.label).isEqualTo(r.issued);
        }

        RunResult pessimistic = results.get(Strategy.DB_PESSIMISTIC_LOCK);
        RunResult redis = results.get(Strategy.REDIS_LUA);

        // DB 방식은 실제로 행 락 대기가 발생한다
        assertThat(pessimistic.rowLockWaits).as("비관적 락 행 락 대기 횟수").isPositive();

        // 같은 부하에서 Redis + Lua 가 처리량은 높고, 꼬리 지연은 낮다
        assertThat(redis.throughput).isGreaterThan(pessimistic.throughput);
        assertThat(redis.p95Millis).isLessThan(pessimistic.p95Millis);
    }

    // ───────────────────────── 실행 / 측정 ─────────────────────────

    private RunResult measure(Strategy strategy, int requests) {
        List<RunResult> samples = new ArrayList<>();
        for (int i = 0; i < MEASURED_REPEATS; i++) samples.add(runOnce(strategy, requests));
        samples.sort(Comparator.comparingDouble(r -> r.throughput));
        return samples.get(samples.size() / 2);
    }

    private RunResult runOnce(Strategy strategy, int requests) {
        reset();
        long[] lockWaitsBefore = rowLockStatus();

        // 두 방식 공통 일정: 요청마다 1s 안의 무작위 시각에 출발 (균등 간격 아님). 시드가 고정이라 일정은 항상 같다.
        Random scheduleRandom = new Random(SCHEDULE_SEED);
        long[] offset = new long[requests];
        for (int i = 0; i < requests; i++) offset[i] = (long) (scheduleRandom.nextDouble() * BURST_WINDOW_NANOS);

        long[] launchAt = new long[requests];  // 실제 출발 시각
        long[] launchLag = new long[requests]; // 계획 출발 시각 → 실제 출발 시각
        long[] latency = new long[requests];
        long[] poolWait = new long[requests];
        long[] lockWait = new long[requests];
        AtomicInteger issued = new AtomicInteger();
        AtomicInteger soldOut = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(requests);
        CountDownLatch ready = new CountDownLatch(requests);
        CountDownLatch armed = new CountDownLatch(1); // 공통 시작 시각이 정해졌음을 알림 (출발 신호 아님)
        CountDownLatch done = new CountDownLatch(requests);
        AtomicLong startAt = new AtomicLong();

        for (int i = 0; i < requests; i++) {
            final int idx = i;
            final long userId = i + 1;
            pool.submit(() -> {
                ready.countDown();
                try {
                    armed.await();
                    long planned = startAt.get() + offset[idx];
                    sleepUntil(planned);
                    long t0 = System.nanoTime();
                    launchAt[idx] = t0;
                    launchLag[idx] = Math.max(0, t0 - planned);
                    long[] timing = new long[2]; // [0]=트랜잭션 시작 시각, [1]=락 쿼리 소요
                    Outcome outcome = switch (strategy) {
                        case DB_PESSIMISTIC_LOCK -> issueWithPessimisticLock(userId, timing);
                        case REDIS_LUA -> issueWithRedisLua(userId);
                    };
                    // 계획 출발 시각부터 잰다: 늦게 출발한 시간도 지연에 포함 (방식 간 부하 조건 통일)
                    latency[idx] = System.nanoTime() - planned;
                    if (strategy.usesDbLock()) {
                        poolWait[idx] = timing[0] - t0;
                        lockWait[idx] = timing[1];
                    }
                    switch (outcome) {
                        case ISSUED -> issued.incrementAndGet();
                        case SOLD_OUT -> soldOut.incrementAndGet();
                        case ERROR -> errors.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    errors.incrementAndGet();
                } catch (Exception e) {
                    log.warn("요청 실패: {}", e.toString());
                    errors.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }

        RunResult result = new RunResult(strategy, requests);
        try {
            ready.await();
            // 모든 스레드가 같은 시각에 깨어나도록 시작 시각을 정해서 알려 준다.
            // (armed 래치가 1,000개 스레드에 전달되는 시간보다 여유를 넉넉히 둔다)
            startAt.set(System.nanoTime() + START_DELAY_NANOS);
            armed.countDown();
            if (!done.await(120, TimeUnit.SECONDS)) throw new IllegalStateException("요청이 120초 안에 끝나지 않음");
            result.wallMillis = (System.nanoTime() - startAt.get()) / 1_000_000.0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } finally {
            pool.shutdownNow();
        }

        long[] lockWaitsAfter = rowLockStatus();
        result.rowLockWaits = lockWaitsAfter[0] - lockWaitsBefore[0];
        result.rowLockTimeMillis = lockWaitsAfter[1] - lockWaitsBefore[1];

        result.issued = issued.get();
        result.soldOut = soldOut.get();
        result.errors = errors.get();
        result.throughput = requests / (result.wallMillis / 1000.0);

        long[] sorted = latency.clone();
        Arrays.sort(sorted);
        result.p50Millis = percentile(sorted, 0.50);
        result.p95Millis = percentile(sorted, 0.95);
        result.p99Millis = percentile(sorted, 0.99);
        result.maxMillis = sorted[sorted.length - 1] / 1_000_000.0;
        result.avgPoolWaitMillis = avgMillis(poolWait);
        result.avgLockWaitMillis = avgMillis(lockWait);
        result.maxLockWaitMillis = Arrays.stream(lockWait).max().orElse(0) / 1_000_000.0;

        // 부하 조건 확인: 공통 시작 시각부터 1s(일정 폭) 안에 실제로 보낸 요청 수
        long windowEnd = startAt.get() + BURST_WINDOW_NANOS;
        result.sentInWindow = (int) Arrays.stream(launchAt).filter(t -> t <= windowEnd).count();

        // 참고용: 계획 대비 실제 출발 지연 (이미 응답 지연에 포함돼 있다)
        long[] sortedLag = launchLag.clone();
        Arrays.sort(sortedLag);
        result.launchLagP50Millis = percentile(sortedLag, 0.50);
        result.launchLagMaxMillis = sortedLag[sortedLag.length - 1] / 1_000_000.0;

        // Redis 방식은 요청 경로에서 DB 를 쓰지 않는다. 배치가 하는 일(10건씩 pop → INSERT)을 흉내 내어
        // 발급분이 DB 에 반영되는 데 걸리는 시간을 따로 잰다. (응답 지연에는 포함되지 않음)
        if (strategy == Strategy.REDIS_LUA) {
            long t0 = System.nanoTime();
            drainQueueToDb();
            result.asyncPersistMillis = (System.nanoTime() - t0) / 1_000_000.0;
        }
        Long persisted = jdbc.queryForObject(
                "SELECT COUNT(*) FROM bench_coupon_issue WHERE promotion_id = ?", Long.class, PROMOTION_ID);
        result.persistedInDb = persisted == null ? 0 : persisted;
        return result;
    }

    /** 정해진 시각까지 잠든다. 스레드가 각자 타이머로 깨어나므로 래치처럼 깨우기가 한 줄로 전달되지 않는다. */
    private static void sleepUntil(long deadlineNanos) {
        long remaining;
        while ((remaining = deadlineNanos - System.nanoTime()) > 0) LockSupport.parkNanos(remaining);
    }

    /** SELECT ... FOR UPDATE 로 재고 행을 잠그고 한도 확인 → INSERT → 카운트 증가. */
    private Outcome issueWithPessimisticLock(long userId, long[] timing) {
        return tx.execute(status -> {
            timing[0] = System.nanoTime(); // 커넥션 획득 + BEGIN 완료 시점
            long l0 = System.nanoTime();
            Map<String, Object> stock = jdbc.queryForMap(
                    "SELECT issued_count, total_capacity FROM bench_coupon_stock WHERE promotion_id = ? FOR UPDATE",
                    PROMOTION_ID);
            timing[1] = System.nanoTime() - l0;

            long issuedCount = ((Number) stock.get("issued_count")).longValue();
            long capacity = ((Number) stock.get("total_capacity")).longValue();
            if (issuedCount >= capacity) return Outcome.SOLD_OUT;

            jdbc.update("INSERT INTO bench_coupon_issue (user_id, promotion_id, issued_at) VALUES (?, ?, NOW(6))",
                    userId, PROMOTION_ID);
            jdbc.update("UPDATE bench_coupon_stock SET issued_count = issued_count + 1 WHERE promotion_id = ?",
                    PROMOTION_ID);
            return Outcome.ISSUED;
        });
    }

    /** 현재 코드의 요청 경로: Lua 로 중복/한도 확인 + 큐 적재를 원자적으로 처리. */
    private Outcome issueWithRedisLua(long userId) {
        try {
            redisQueue.tryPush(String.valueOf(userId), String.valueOf(PROMOTION_ID));
            return Outcome.ISSUED;
        } catch (CouponIssueException e) {
            return e.getErrorCode() == ErrorCode.COUPON_ISSUANCE_CLOSED ? Outcome.SOLD_OUT : Outcome.ERROR;
        }
    }

    /** 배치(RedisCouponReader + CouponIssuedWriter)처럼 10건씩 꺼내 한 트랜잭션으로 INSERT. */
    private void drainQueueToDb() {
        while (true) {
            List<String> chunk = redisTemplate.opsForList().leftPop(RedisKey.COUPON_REQUEST_QUEUE_KEY, 10);
            if (chunk == null || chunk.isEmpty()) return;
            List<Object[]> rows = new ArrayList<>(chunk.size());
            for (String raw : chunk) {
                String[] parts = raw.split(":");
                rows.add(new Object[]{Long.parseLong(parts[0]), Long.parseLong(parts[1])});
            }
            tx.executeWithoutResult(status -> jdbc.batchUpdate(
                    "INSERT INTO bench_coupon_issue (user_id, promotion_id, issued_at) VALUES (?, ?, NOW(6))", rows));
        }
    }

    /** [Innodb_row_lock_waits, Innodb_row_lock_time(ms)] */
    private long[] rowLockStatus() {
        Map<String, Long> status = new HashMap<>();
        jdbc.query("SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits', 'Innodb_row_lock_time')",
                rs -> {
                    status.put(rs.getString(1), rs.getLong(2));
                });
        return new long[]{
                status.getOrDefault("Innodb_row_lock_waits", 0L),
                status.getOrDefault("Innodb_row_lock_time", 0L)
        };
    }

    private static double percentile(long[] sortedNanos, double p) {
        int idx = (int) Math.ceil(p * sortedNanos.length) - 1;
        return sortedNanos[Math.max(0, Math.min(idx, sortedNanos.length - 1))] / 1_000_000.0;
    }

    private static double avgMillis(long[] nanos) {
        return Arrays.stream(nanos).average().orElse(0) / 1_000_000.0;
    }

    // ───────────────────────── 리포트 ─────────────────────────

    private void report(Map<Strategy, RunResult> results) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 발급 수량 제한: DB 트랜잭션 락 vs Redis + Lua\n\n");
        sb.append(String.format("> 부하: %,d건을 %s 안의 무작위 시각에 출발시키는 같은 일정 (시드 고정 · 두 방식 동일)%n",
                REQUESTS, windowLabel()));
        sb.append("> 응답 지연은 계획 출발 시각부터 측정 (늦게 출발한 시간도 해당 방식의 지연에 포함)\n");
        sb.append(String.format("> 재고 %d개 · DB 커넥션 풀 %d · 각 값은 %d회 측정 중 처리량 중앙값%n%n",
                STOCK, DB_POOL_SIZE, MEASURED_REPEATS));

        appendSummary(sb, results);
        appendDetail(sb, results);

        String report = sb.toString();
        log.info("\n{}", report);
        try {
            Files.createDirectories(REPORT_FILE.getParent());
            Files.writeString(REPORT_FILE, report, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("리포트 저장 실패: {}", e.toString());
        }
    }

    /** Redis + Lua 의 개선 효과를 한눈에 보이게 요약한다. */
    private void appendSummary(StringBuilder sb, Map<Strategy, RunResult> r) {
        RunResult pess = r.get(Strategy.DB_PESSIMISTIC_LOCK);
        RunResult redis = r.get(Strategy.REDIS_LUA);

        sb.append("### 요약 (Redis + Lua 기준)\n\n");
        TextTable t = new TextTable(new boolean[]{false, true, true},
                "지표", "Redis + Lua", "vs DB 비관적 락");
        t.row("처리량", String.format("%,.0f req/s", redis.throughput),
                String.format("%s (%,.0f req/s)", times(redis.throughput, pess.throughput), pess.throughput));
        summaryLatencyRow(t, "p95 지연", pess.p95Millis, redis.p95Millis);
        summaryLatencyRow(t, "p99 지연", pess.p99Millis, redis.p99Millis);
        t.row("평균 DB 대기 (풀 + 락)", "없음",
                String.format("%s 제거", ms(pess.avgPoolWaitMillis + pess.avgLockWaitMillis)));
        t.row("InnoDB 행 락 대기", String.format("%,d회", redis.rowLockWaits),
                String.format("%,d회 제거", pess.rowLockWaits));
        sb.append(t.render()).append('\n');

        boolean consistent = r.values().stream().allMatch(x ->
                x.issued == Math.min(REQUESTS, STOCK) && x.errors == 0 && x.persistedInDb == x.issued);
        sb.append(consistent
                ? String.format("정합성: 두 방식 모두 정확히 %d장 발급 · 에러 0 · DB 반영 %d건%n%n", STOCK, STOCK)
                : "정합성: [주의] 발급 수 / 에러 / DB 반영 불일치 — 아래 상세 표 확인\n\n");
    }

    private static void summaryLatencyRow(TextTable t, String name, double pess, double redis) {
        t.row(name, ms(redis), String.format("%s (%s)", reduction(pess, redis), ms(pess)));
    }

    /** 지표(행) × 방식(열) 상세 표. 맨 위 3개 행은 1s 안에 실제로 보낸 요청 수와, 계획 대비 실제 출발 지연(참고용)을 보여 준다. */
    private void appendDetail(StringBuilder sb, Map<Strategy, RunResult> r) {
        RunResult pess = r.get(Strategy.DB_PESSIMISTIC_LOCK);
        RunResult redis = r.get(Strategy.REDIS_LUA);

        TextTable t = new TextTable(new boolean[]{false, true, true},
                "지표", pess.strategy.shortLabel, redis.strategy.shortLabel);
        t.row(String.format("시작 후 %s 안에 보낸 요청", windowLabel()), sent(pess), sent(redis));
        t.row("출발 지연 p50 (계획→실제, 지연에 포함)", ms(pess.launchLagP50Millis), ms(redis.launchLagP50Millis));
        t.row("출발 지연 max (계획→실제, 지연에 포함)", ms(pess.launchLagMaxMillis), ms(redis.launchLagMaxMillis));
        t.row("처리량 (req/s)", String.format("%,.0f", pess.throughput), String.format("%,.0f", redis.throughput));
        t.row("p50 지연", ms(pess.p50Millis), ms(redis.p50Millis));
        t.row("p95 지연", ms(pess.p95Millis), ms(redis.p95Millis));
        t.row("p99 지연", ms(pess.p99Millis), ms(redis.p99Millis));
        t.row("max 지연", ms(pess.maxMillis), ms(redis.maxMillis));
        t.row("평균 커넥션 풀 대기", ms(pess.avgPoolWaitMillis), "-");
        t.row("평균 락 대기", ms(pess.avgLockWaitMillis), "-");
        t.row("최대 락 대기", ms(pess.maxLockWaitMillis), "-");
        t.row("InnoDB 락 대기 횟수", String.format("%,d", pess.rowLockWaits), String.format("%,d", redis.rowLockWaits));
        t.row("InnoDB 락 대기 합", ms(pess.rowLockTimeMillis), ms(redis.rowLockTimeMillis));
        t.row("발급 / 품절", issuedSoldOut(pess), issuedSoldOut(redis));
        t.row("DB 반영", "요청 안에서", "비동기 " + ms(redis.asyncPersistMillis));

        sb.append("### 상세\n\n");
        sb.append(t.render());
    }

    private static String sent(RunResult r) {
        return String.format("%,d / %,d", r.sentInWindow, r.requests);
    }

    /** 출발 일정 폭 표기: 1초 단위로 나누어떨어지면 "1s", 아니면 "500ms" */
    private static String windowLabel() {
        return BURST_WINDOW_NANOS % 1_000_000_000L == 0
                ? (BURST_WINDOW_NANOS / 1_000_000_000L) + "s"
                : (BURST_WINDOW_NANOS / 1_000_000L) + "ms";
    }

    private static String issuedSoldOut(RunResult r) {
        return String.format("%d / %,d", r.issued, r.soldOut);
    }

    private static String ms(double millis) {
        return millis >= 100 ? String.format("%,.0f ms", millis) : String.format("%.1f ms", millis);
    }

    /** 처리량 개선 배수: "31.3배" */
    private static String times(double improved, double baseline) {
        return baseline <= 0 ? "-" : String.format("%.1f배", improved / baseline);
    }

    /** 지연 감소율: "97.6% 감소" */
    private static String reduction(double baseline, double improved) {
        return baseline <= 0 ? "-" : String.format("%.1f%% 감소", (1 - improved / baseline) * 100);
    }

    /** 콘솔(고정폭 글꼴)에서도 열이 맞도록 한글을 2칸으로 계산해 패딩하는 마크다운 표. */
    static final class TextTable {
        private final String[] header;
        private final boolean[] rightAlign;
        private final List<String[]> rows = new ArrayList<>();

        TextTable(boolean[] rightAlign, String... header) {
            this.header = header;
            this.rightAlign = rightAlign;
        }

        void row(String... cells) {
            rows.add(cells);
        }

        String render() {
            int[] widths = new int[header.length];
            for (int c = 0; c < header.length; c++) {
                widths[c] = Math.max(3, displayWidth(header[c]));
                for (String[] row : rows) widths[c] = Math.max(widths[c], displayWidth(row[c]));
            }
            StringBuilder sb = new StringBuilder();
            appendLine(sb, header, widths);
            sb.append('|');
            for (int c = 0; c < header.length; c++) {
                String dashes = "-".repeat(widths[c] + 1);
                sb.append(rightAlign[c] ? dashes + ":" : ":" + dashes).append('|');
            }
            sb.append('\n');
            for (String[] row : rows) appendLine(sb, row, widths);
            return sb.toString();
        }

        private void appendLine(StringBuilder sb, String[] cells, int[] widths) {
            sb.append('|');
            for (int c = 0; c < cells.length; c++) {
                String pad = " ".repeat(widths[c] - displayWidth(cells[c]));
                sb.append(' ').append(rightAlign[c] ? pad + cells[c] : cells[c] + pad).append(" |");
            }
            sb.append('\n');
        }

        private static int displayWidth(String s) {
            return s.codePoints().map(cp ->
                    (cp >= 0x1100 && cp <= 0x115F) || (cp >= 0x2E80 && cp <= 0xA4CF)
                            || (cp >= 0xAC00 && cp <= 0xD7A3) || (cp >= 0xF900 && cp <= 0xFAFF)
                            || (cp >= 0xFF00 && cp <= 0xFF60) ? 2 : 1).sum();
        }
    }

    static final class RunResult {
        final Strategy strategy;
        final int requests;
        int issued;
        int soldOut;
        int errors;
        long persistedInDb;
        double wallMillis;
        double throughput;
        double p50Millis;
        double p95Millis;
        double p99Millis;
        double maxMillis;
        double avgPoolWaitMillis;
        double avgLockWaitMillis;
        double maxLockWaitMillis;
        long rowLockWaits;
        long rowLockTimeMillis;
        double asyncPersistMillis;
        int sentInWindow;          // 공통 시작 시각부터 1s 안에 실제로 보낸 요청 수
        double launchLagP50Millis; // 계획 출발 시각 → 실제 출발 시각 지연 p50
        double launchLagMaxMillis; // 같은 지연의 최대값

        RunResult(Strategy strategy, int requests) {
            this.strategy = strategy;
            this.requests = requests;
        }
    }
}
