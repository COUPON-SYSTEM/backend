package com.company.demo.giftcoupon.queue;

import com.company.demo.common.constant.RedisKey;
import com.company.demo.giftcoupon.batch.queue.CouponRequestRedisQueue;
import com.company.demo.giftcoupon.exception.CouponIssueException;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Lua 스크립트(push_if_under_limit.lua)의 원자성을 멀티스레드 환경에서 검증하는 통합 테스트.
 *
 * <p>사전 조건: localhost:6379에 Redis가 실행 중이어야 합니다.</p>
 * <ul>
 *   <li>Windows: Redis for Windows 설치 또는 WSL에서 {@code redis-server --daemonize yes}</li>
 *   <li>Mac/Linux: {@code redis-server --daemonize yes}</li>
 * </ul>
 * <p>Redis가 없으면 테스트가 skip됩니다.</p>
 */
@DisplayName("CouponRequestRedisQueue 동시성 통합 테스트 - Lua 스크립트 원자성 검증")
class CouponRequestRedisQueueConcurrencyTest {

    private static final String REDIS_HOST = "localhost";
    private static final int REDIS_PORT = 6379;

    static LettuceConnectionFactory connectionFactory;
    static RedisTemplate<String, String> redisTemplate;

    CouponRequestRedisQueue couponRequestRedisQueue;

    @BeforeAll
    static void connectRedis() {
        connectionFactory = new LettuceConnectionFactory(REDIS_HOST, REDIS_PORT);
        connectionFactory.afterPropertiesSet();

        // Redis 연결 가능한지 확인 — 불가능하면 전체 테스트 skip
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
    }

    @AfterAll
    static void disconnect() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void setUp() {
        // 테스트용 키만 정리 (FLUSHALL 대신 안전하게 패턴 삭제)
        redisTemplate.delete(RedisKey.COUPON_REQUEST_QUEUE_KEY);
        redisTemplate.delete(RedisKey.COUPON_TOTAL_COUNT_KEY);
        // coupon:user:* guard 키 정리
        var guardKeys = redisTemplate.keys(RedisKey.COUPON_USER_GUARD_PREFIX + "*");
        if (guardKeys != null && !guardKeys.isEmpty()) {
            redisTemplate.delete(guardKeys);
        }

        couponRequestRedisQueue = new CouponRequestRedisQueue(redisTemplate);
        couponRequestRedisQueue.initScript();
    }

    @Test
    @DisplayName("시나리오 A: 200명 동시 요청, 최대 100명만 성공")
    void scenario_A_200ConcurrentUsers_only100Succeed() throws InterruptedException {
        int totalUsers = 200;
        int maxCapacity = 100;

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger closedCount = new AtomicInteger(0);
        AtomicInteger otherErrorCount = new AtomicInteger(0);

        ExecutorService executor = Executors.newFixedThreadPool(totalUsers);
        CountDownLatch readyLatch = new CountDownLatch(totalUsers);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(totalUsers);

        for (int i = 0; i < totalUsers; i++) {
            final String userId = "user" + i;
            executor.submit(() -> {
                try {
                    readyLatch.countDown();
                    startLatch.await();
                    couponRequestRedisQueue.tryPush(userId, "promo1");
                    successCount.incrementAndGet();
                } catch (CouponIssueException e) {
                    switch (e.getErrorCode()) {
                        case COUPON_ISSUANCE_CLOSED -> closedCount.incrementAndGet();
                        default -> otherErrorCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        readyLatch.await();
        startLatch.countDown();
        doneLatch.await(30, TimeUnit.SECONDS);
        executor.shutdown();

        Long queueSize = redisTemplate.opsForList().size(RedisKey.COUPON_REQUEST_QUEUE_KEY);
        String countValue = redisTemplate.opsForValue().get(RedisKey.COUPON_TOTAL_COUNT_KEY);

        System.out.println("=== 시나리오 A 결과 ===");
        System.out.println("성공: " + successCount.get());
        System.out.println("한도초과 실패: " + closedCount.get());
        System.out.println("기타 에러: " + otherErrorCount.get());
        System.out.println("Redis queue size: " + queueSize);
        System.out.println("Redis count: " + countValue);

        assertThat(successCount.get()).isEqualTo(maxCapacity);
        assertThat(closedCount.get()).isEqualTo(totalUsers - maxCapacity);
        assertThat(otherErrorCount.get()).isZero();
        assertThat(queueSize).isEqualTo(maxCapacity);
        assertThat(Integer.parseInt(countValue)).isEqualTo(maxCapacity);
    }

    @Test
    @DisplayName("시나리오 B: 같은 유저가 10번 동시 요청, 1번만 성공")
    void scenario_B_sameUser10ConcurrentRequests_only1Succeeds() throws InterruptedException {
        int requestCount = 10;

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger duplicateCount = new AtomicInteger(0);
        AtomicInteger otherErrorCount = new AtomicInteger(0);

        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        CountDownLatch readyLatch = new CountDownLatch(requestCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(requestCount);

        for (int i = 0; i < requestCount; i++) {
            executor.submit(() -> {
                try {
                    readyLatch.countDown();
                    startLatch.await();
                    couponRequestRedisQueue.tryPush("user1", "promo1");
                    successCount.incrementAndGet();
                } catch (CouponIssueException e) {
                    switch (e.getErrorCode()) {
                        case DUPLICATE_USER_REQUEST -> duplicateCount.incrementAndGet();
                        default -> otherErrorCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        readyLatch.await();
        startLatch.countDown();
        doneLatch.await(10, TimeUnit.SECONDS);
        executor.shutdown();

        Long queueSize = redisTemplate.opsForList().size(RedisKey.COUPON_REQUEST_QUEUE_KEY);
        String guardValue = redisTemplate.opsForValue().get(RedisKey.COUPON_USER_GUARD_PREFIX + "user1:promo1");

        System.out.println("=== 시나리오 B 결과 ===");
        System.out.println("성공: " + successCount.get());
        System.out.println("중복 실패: " + duplicateCount.get());
        System.out.println("기타 에러: " + otherErrorCount.get());
        System.out.println("Redis queue size: " + queueSize);
        System.out.println("Guard key 존재: " + guardValue);

        assertThat(successCount.get()).isEqualTo(1);
        assertThat(duplicateCount.get()).isEqualTo(requestCount - 1);
        assertThat(otherErrorCount.get()).isZero();
        assertThat(queueSize).isEqualTo(1);
    }

    @Test
    @DisplayName("시나리오 C: 서로 다른 유저 130명 + 중복 유저 20명 혼합 (총 150요청), 최대 100명만 진입")
    void scenario_C_130UniqueUsers_20Duplicates_maxCapacityEnforced() throws InterruptedException {
        int uniqueUsers = 130;
        int duplicateRequests = 20;
        int totalRequests = uniqueUsers + duplicateRequests;

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger closedCount = new AtomicInteger(0);
        AtomicInteger duplicateCount = new AtomicInteger(0);
        AtomicInteger otherErrorCount = new AtomicInteger(0);

        ExecutorService executor = Executors.newFixedThreadPool(totalRequests);
        CountDownLatch readyLatch = new CountDownLatch(totalRequests);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(totalRequests);

        for (int i = 0; i < uniqueUsers; i++) {
            final String userId = "user" + i;
            executor.submit(() -> {
                try {
                    readyLatch.countDown();
                    startLatch.await();
                    couponRequestRedisQueue.tryPush(userId, "promo1");
                    successCount.incrementAndGet();
                } catch (CouponIssueException e) {
                    switch (e.getErrorCode()) {
                        case COUPON_ISSUANCE_CLOSED -> closedCount.incrementAndGet();
                        case DUPLICATE_USER_REQUEST -> duplicateCount.incrementAndGet();
                        default -> otherErrorCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        for (int i = 0; i < duplicateRequests; i++) {
            final String userId = "user" + i;
            executor.submit(() -> {
                try {
                    readyLatch.countDown();
                    startLatch.await();
                    couponRequestRedisQueue.tryPush(userId, "promo1");
                    successCount.incrementAndGet();
                } catch (CouponIssueException e) {
                    switch (e.getErrorCode()) {
                        case COUPON_ISSUANCE_CLOSED -> closedCount.incrementAndGet();
                        case DUPLICATE_USER_REQUEST -> duplicateCount.incrementAndGet();
                        default -> otherErrorCount.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        readyLatch.await();
        startLatch.countDown();
        doneLatch.await(30, TimeUnit.SECONDS);
        executor.shutdown();

        Long queueSize = redisTemplate.opsForList().size(RedisKey.COUPON_REQUEST_QUEUE_KEY);
        String countValue = redisTemplate.opsForValue().get(RedisKey.COUPON_TOTAL_COUNT_KEY);
        int totalHandled = successCount.get() + closedCount.get() + duplicateCount.get() + otherErrorCount.get();

        System.out.println("=== 시나리오 C 결과 ===");
        System.out.println("성공: " + successCount.get());
        System.out.println("한도초과 실패: " + closedCount.get());
        System.out.println("중복 실패: " + duplicateCount.get());
        System.out.println("기타 에러: " + otherErrorCount.get());
        System.out.println("Redis queue size: " + queueSize);
        System.out.println("Redis count: " + countValue);

        assertThat(totalHandled).isEqualTo(totalRequests);
        assertThat(successCount.get()).isLessThanOrEqualTo(100);
        assertThat(queueSize).isEqualTo(successCount.get());
        assertThat(Integer.parseInt(countValue)).isEqualTo(successCount.get());
        assertThat(duplicateCount.get()).isGreaterThanOrEqualTo(1);
        assertThat(otherErrorCount.get()).isZero();
        assertThat(successCount.get() + closedCount.get() + duplicateCount.get())
                .isEqualTo(totalRequests);
    }
}
