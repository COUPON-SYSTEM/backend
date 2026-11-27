package com.company.demo.giftcoupon.queue;

import com.company.demo.common.constant.RedisKey;
import com.company.demo.giftcoupon.batch.queue.CouponRequestRedisQueue;
import com.company.demo.giftcoupon.exception.CouponIssueException;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 선착순 쿠폰 이벤트 부하 테스트 - 재고 조회/차감 과정의 경쟁 상태 검증.
 *
 * <p>상황: 재고보다 많은 사용자가 짧은 시간 내에 발급을 요청한다.</p>
 * <ul>
 *   <li>초기 재고: 100개</li>
 *   <li>발급 요청: 150건</li>
 *   <li>도착 분포: 50ms 구간 안에서 요청마다 무작위 시점에 도착</li>
 * </ul>
 *
 * <p>Lua 없이 "재고 조회(GET) → 비교 → 적재(RPUSH) → 차감(INCR)"을 개별 명령으로 실행하면
 * 조회와 차감 사이에 다른 요청이 끼어들어 재고를 초과해 발급된다(check-then-act race).
 * 같은 부하에서 Lua 스크립트(push_if_under_limit.lua)는 정확히 재고만큼만 발급한다.</p>
 *
 * <p>사전 조건: localhost:6379에 Redis가 실행 중이어야 합니다. 없으면 skip됩니다.</p>
 */
@DisplayName("선착순 쿠폰 부하 테스트 - 재고 100개, 요청 150건, 50ms 내 무작위 도착")
class CouponRequestNonAtomicOverIssueTest {

    private static final String REDIS_HOST = "localhost";
    private static final int REDIS_PORT = 6379;

    private static final int INITIAL_STOCK = 100;        // 초기 재고
    private static final int TOTAL_REQUESTS = 150;       // 발급 요청 수
    private static final long ARRIVAL_WINDOW_MS = 50;    // 요청이 집중되는 구간
    private static final String PROMOTION_ID = "promo1";

    static LettuceConnectionFactory connectionFactory;
    static RedisTemplate<String, String> redisTemplate;

    @BeforeAll
    static void connectRedis() {
        connectionFactory = new LettuceConnectionFactory(REDIS_HOST, REDIS_PORT);
        connectionFactory.afterPropertiesSet();

        try {
            RedisConnection conn = connectionFactory.getConnection();
            conn.ping();
            conn.close();
        } catch (Exception e) {
            connectionFactory.destroy();
            assumeTrue(false,
                    "Redis가 " + REDIS_HOST + ":" + REDIS_PORT + "에서 실행 중이지 않습니다. "
                    + "테스트 전 redis-server를 시작해 주세요.");
        }

        redisTemplate = new RedisTemplate<>();
        redisTemplate.setConnectionFactory(connectionFactory);
        redisTemplate.setKeySerializer(new StringRedisSerializer());
        redisTemplate.setValueSerializer(new StringRedisSerializer());
        redisTemplate.afterPropertiesSet();

        warmUp();
    }

    /**
     * 측정 전 예열. JVM 기동 직후에는 Redis 클라이언트/직렬화 코드가 아직 JIT 컴파일되지 않아
     * 요청 1건 처리에 수십 ms가 걸린다. 운영 서버처럼 예열된 상태에서 측정하기 위해
     * 같은 명령(GET, RPUSH, INCR, Lua)을 별도 키로 충분히 실행한 뒤 정리한다.
     */
    private static void warmUp() {
        String queueKey = "warmup:queue";
        String countKey = "warmup:count";
        CouponRequestRedisQueue queue = new CouponRequestRedisQueue(redisTemplate);
        queue.initScript();

        ExecutorService executor = Executors.newFixedThreadPool(16);
        try {
            for (int round = 0; round < 5; round++) {
                List<Callable<Object>> tasks = new ArrayList<>();
                for (int i = 0; i < 400; i++) {
                    final String userId = "warmup" + round + "_" + i;
                    tasks.add(() -> {
                        redisTemplate.opsForValue().get(countKey);
                        redisTemplate.opsForList().rightPush(queueKey, userId);
                        redisTemplate.opsForValue().increment(countKey);
                        try {
                            queue.tryPush(userId, "warmup");
                        } catch (CouponIssueException ignored) {
                            // 한도 초과/중복은 예열 목적상 무시
                        }
                        return null;
                    });
                }
                executor.invokeAll(tasks);
                cleanUpCouponKeys();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            executor.shutdown();
            redisTemplate.delete(List.of(queueKey, countKey));
        }
    }

    private static void cleanUpCouponKeys() {
        redisTemplate.delete(RedisKey.COUPON_REQUEST_QUEUE_KEY);
        redisTemplate.delete(RedisKey.COUPON_TOTAL_COUNT_KEY);
        Set<String> guardKeys = redisTemplate.keys(RedisKey.COUPON_USER_GUARD_PREFIX + "*");
        if (guardKeys != null && !guardKeys.isEmpty()) {
            redisTemplate.delete(guardKeys);
        }
    }

    @AfterAll
    static void disconnect() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void setUp() {
        cleanUpCouponKeys();
    }

    // ---------------------------------------------------------------------
    // 부하 생성기: 요청 150건을 50ms 구간 안의 무작위 시점에 도착시킨다
    // ---------------------------------------------------------------------

    @FunctionalInterface
    private interface CouponRequest {
        /** @return true=발급 성공, false=재고 소진으로 거절 */
        boolean issue(String userId);
    }

    private record LoadResult(int success, int rejected, long windowMicros, long avgLatencyMicros, long maxLatencyMicros) {}

    private LoadResult runLoad(CouponRequest request) throws InterruptedException {
        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger rejectedCount = new AtomicInteger();
        long[] arrivedAt = new long[TOTAL_REQUESTS];
        long[] finishedAt = new long[TOTAL_REQUESTS];

        // 요청마다 0~50ms 사이 무작위 도착 시점을 정하고, 도착 순서대로 정렬
        long windowNanos = TimeUnit.MILLISECONDS.toNanos(ARRIVAL_WINDOW_MS);
        long[] offsets = ThreadLocalRandom.current().longs(TOTAL_REQUESTS, 0, windowNanos).sorted().toArray();

        ExecutorService executor = Executors.newFixedThreadPool(TOTAL_REQUESTS);
        CountDownLatch readyLatch = new CountDownLatch(TOTAL_REQUESTS);
        CountDownLatch doneLatch = new CountDownLatch(TOTAL_REQUESTS);
        CountDownLatch[] go = new CountDownLatch[TOTAL_REQUESTS];

        for (int i = 0; i < TOTAL_REQUESTS; i++) {
            final int idx = i;
            final String userId = "user" + i;
            go[i] = new CountDownLatch(1);
            executor.submit(() -> {
                try {
                    readyLatch.countDown();
                    go[idx].await();                       // 자기 도착 시점까지 블로킹 대기 (CPU 점유 없음)
                    arrivedAt[idx] = System.nanoTime();

                    if (request.issue(userId)) {
                        successCount.incrementAndGet();
                    } else {
                        rejectedCount.incrementAndGet();
                    }
                } catch (CouponIssueException e) {
                    rejectedCount.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    finishedAt[idx] = System.nanoTime();
                    doneLatch.countDown();
                }
            });
        }

        readyLatch.await();

        // 디스패처: 이 스레드 하나만 정밀 대기하며, 각 요청을 정해진 시점에 출발시킨다
        // (요청 스레드 150개가 모두 spin하면 Redis 클라이언트 I/O 스레드가 CPU를 못 받아 결과가 왜곡됨)
        long base = System.nanoTime();
        for (int i = 0; i < TOTAL_REQUESTS; i++) {
            long fireAt = base + offsets[i];
            while (System.nanoTime() < fireAt) {
                Thread.onSpinWait();
            }
            go[i].countDown();
        }

        assertThat(doneLatch.await(30, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        long first = java.util.Arrays.stream(arrivedAt).min().orElse(0);
        long last = java.util.Arrays.stream(arrivedAt).max().orElse(0);
        long[] latencies = new long[TOTAL_REQUESTS];
        for (int i = 0; i < TOTAL_REQUESTS; i++) {
            latencies[i] = TimeUnit.NANOSECONDS.toMicros(finishedAt[i] - arrivedAt[i]);
        }
        long avgLatency = (long) java.util.Arrays.stream(latencies).average().orElse(0);
        long maxLatency = java.util.Arrays.stream(latencies).max().orElse(0);
        return new LoadResult(successCount.get(), rejectedCount.get(),
                TimeUnit.NANOSECONDS.toMicros(last - first), avgLatency, maxLatency);
    }

    // ---------------------------------------------------------------------
    // Lua 없이 구현한 발급 (push_if_under_limit.lua를 명령 단위로 쪼갠 버전)
    // ---------------------------------------------------------------------

    private boolean issueWithoutLua(String userId) {
        // 1) 재고 조회
        if (issuedCount() >= INITIAL_STOCK) {
            return false;
        }
        // 2) 적재 + 차감 (조회와 차감 사이에 다른 요청이 끼어들 수 있음)
        redisTemplate.opsForList().rightPush(RedisKey.COUPON_REQUEST_QUEUE_KEY, userId + ":" + PROMOTION_ID);
        redisTemplate.opsForValue().increment(RedisKey.COUPON_TOTAL_COUNT_KEY);
        return true;
    }

    private long issuedCount() {
        String raw = redisTemplate.opsForValue().get(RedisKey.COUPON_TOTAL_COUNT_KEY);
        return raw == null ? 0L : Long.parseLong(raw);
    }

    private long queueSize() {
        Long size = redisTemplate.opsForList().size(RedisKey.COUPON_REQUEST_QUEUE_KEY);
        return size == null ? 0L : size;
    }

    private void printResult(String title, LoadResult r) {
        System.out.println("=== " + title + " ===");
        System.out.println("초기 재고: " + INITIAL_STOCK + ", 요청: " + TOTAL_REQUESTS
                + ", 실제 도착 구간: " + (r.windowMicros() / 1000.0) + "ms");
        System.out.println("요청 처리 시간: 평균 " + (r.avgLatencyMicros() / 1000.0) + "ms, 최대 " + (r.maxLatencyMicros() / 1000.0) + "ms");
        System.out.println("성공: " + r.success() + ", 거절: " + r.rejected());
        System.out.println("Redis queue size: " + queueSize() + ", Redis count: " + issuedCount());
        System.out.println("초과 발급: " + Math.max(0, r.success() - INITIAL_STOCK));
    }

    @Test
    @DisplayName("[Lua 미적용] 재고 조회와 차감 사이 경쟁 상태로 재고 100개를 초과해 발급된다")
    void withoutLua_overIssuesBeyondStock() throws InterruptedException {
        LoadResult result = runLoad(this::issueWithoutLua);

        printResult("Lua 미적용", result);

        assertThat(result.success() + result.rejected()).isEqualTo(TOTAL_REQUESTS);
        assertThat(result.success()).isGreaterThan(INITIAL_STOCK);
        assertThat(queueSize()).isEqualTo(result.success());
        assertThat(issuedCount()).isEqualTo(result.success());
    }

    @Test
    @DisplayName("[Lua 적용] 같은 부하에서도 정확히 재고 100개만 발급되고 50건은 거절된다")
    void withLua_issuesExactlyStock() throws InterruptedException {
        CouponRequestRedisQueue queue = new CouponRequestRedisQueue(redisTemplate);
        queue.initScript();

        LoadResult result = runLoad(userId -> {
            queue.tryPush(userId, PROMOTION_ID);   // 한도 초과 시 CouponIssueException
            return true;
        });

        printResult("Lua 적용", result);

        assertThat(result.success()).isEqualTo(INITIAL_STOCK);
        assertThat(result.rejected()).isEqualTo(TOTAL_REQUESTS - INITIAL_STOCK);
        assertThat(queueSize()).isEqualTo(INITIAL_STOCK);
        assertThat(issuedCount()).isEqualTo(INITIAL_STOCK);
        System.out.println();
        System.out.println();
        System.out.println();
        System.out.println();
        System.out.println();
        System.out.println();
        System.out.println();
    }
}
