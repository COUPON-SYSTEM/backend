package com.company.demo.giftcoupon.queue;

import com.company.demo.common.constant.RedisKey;
import com.company.demo.common.response.error.ErrorCode;
import com.company.demo.giftcoupon.batch.queue.CouponRequestRedisQueue;
import com.company.demo.giftcoupon.exception.CouponIssueException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("CouponRequestRedisQueue 단위 테스트 - push_if_under_limit.lua 스크립트 검증")
class CouponRequestRedisQueueTest {

    @Mock
    private RedisTemplate<String, String> redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private ListOperations<String, String> listOperations;

    private CouponRequestRedisQueue couponRequestRedisQueue;

    private static final String TEST_USER_ID = "user123";
    private static final String TEST_PROMOTION_ID = "promo456";
    private static final String EXPECTED_VALUE = TEST_USER_ID + ":" + TEST_PROMOTION_ID;
    private static final List<String> EXPECTED_KEYS = Arrays.asList(
            RedisKey.COUPON_REQUEST_QUEUE_KEY,
            RedisKey.COUPON_TOTAL_COUNT_KEY,
            RedisKey.COUPON_USER_GUARD_PREFIX
    );

    @BeforeEach
    void setUp() {
        couponRequestRedisQueue = new CouponRequestRedisQueue(redisTemplate);
        couponRequestRedisQueue.initScript();

        // tryPush 내부의 로깅용 Redis 호출 stub
        lenient().when(redisTemplate.opsForList()).thenReturn(listOperations);
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(listOperations.size(anyString())).thenReturn(0L);
        lenient().when(valueOperations.get(anyString())).thenReturn(null);
    }

    @Test
    @DisplayName("Lua 스크립트 반환값 1: 정상적으로 큐에 push 성공")
    void tryPush_success_whenScriptReturns1() {
        // GIVEN: Lua 스크립트가 1(성공)을 반환
        when(redisTemplate.execute(any(RedisScript.class), eq(EXPECTED_KEYS), eq("100"), eq(EXPECTED_VALUE)))
                .thenReturn(1L);

        // WHEN & THEN: 예외 없이 정상 반환
        couponRequestRedisQueue.tryPush(TEST_USER_ID, TEST_PROMOTION_ID);

        // Lua 스크립트가 실행되었는지 검증
        verify(redisTemplate).execute(any(RedisScript.class), eq(EXPECTED_KEYS), eq("100"), eq(EXPECTED_VALUE));
    }

    @Test
    @DisplayName("Lua 스크립트 반환값 0: 누적 발급 한도 초과 시 COUPON_ISSUANCE_CLOSED 예외 발생")
    void tryPush_throwsCouponIssuanceClosed_whenScriptReturns0() {
        // GIVEN: Lua 스크립트가 0(한도 초과)을 반환
        when(redisTemplate.execute(any(RedisScript.class), eq(EXPECTED_KEYS), eq("100"), eq(EXPECTED_VALUE)))
                .thenReturn(0L);

        // WHEN & THEN
        assertThatThrownBy(() -> couponRequestRedisQueue.tryPush(TEST_USER_ID, TEST_PROMOTION_ID))
                .isInstanceOf(CouponIssueException.class)
                .satisfies(ex -> assertThat(((CouponIssueException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.COUPON_ISSUANCE_CLOSED));
    }

    @Test
    @DisplayName("Lua 스크립트 반환값 -1: 중복 유저 요청 시 DUPLICATE_USER_REQUEST 예외 발생")
    void tryPush_throwsDuplicateUserRequest_whenScriptReturnsMinus1() {
        // GIVEN: Lua 스크립트가 -1(중복 유저)을 반환
        when(redisTemplate.execute(any(RedisScript.class), eq(EXPECTED_KEYS), eq("100"), eq(EXPECTED_VALUE)))
                .thenReturn(-1L);

        // WHEN & THEN
        assertThatThrownBy(() -> couponRequestRedisQueue.tryPush(TEST_USER_ID, TEST_PROMOTION_ID))
                .isInstanceOf(CouponIssueException.class)
                .satisfies(ex -> assertThat(((CouponIssueException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.DUPLICATE_USER_REQUEST));
    }

    @Test
    @DisplayName("Lua 스크립트가 예상치 못한 값을 반환하면 COUPON_REDIS_FAILED 예외 발생")
    void tryPush_throwsCouponRedisFailed_whenScriptReturnsUnexpectedValue() {
        // GIVEN: Lua 스크립트가 예상치 못한 값(99)을 반환
        when(redisTemplate.execute(any(RedisScript.class), eq(EXPECTED_KEYS), eq("100"), eq(EXPECTED_VALUE)))
                .thenReturn(99L);

        // WHEN & THEN
        assertThatThrownBy(() -> couponRequestRedisQueue.tryPush(TEST_USER_ID, TEST_PROMOTION_ID))
                .isInstanceOf(CouponIssueException.class)
                .satisfies(ex -> assertThat(((CouponIssueException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.COUPON_REDIS_FAILED));
    }

    @Test
    @DisplayName("Redis 연결 실패 시 REDIS_CONNECTION_FAILED 예외 발생")
    void tryPush_throwsRedisConnectionFailed_whenDataAccessExceptionOccurs() {
        // GIVEN: Redis 연결 실패
        when(redisTemplate.execute(any(RedisScript.class), eq(EXPECTED_KEYS), eq("100"), eq(EXPECTED_VALUE)))
                .thenThrow(new DataAccessException("Redis connection failed") {});

        // WHEN & THEN
        assertThatThrownBy(() -> couponRequestRedisQueue.tryPush(TEST_USER_ID, TEST_PROMOTION_ID))
                .isInstanceOf(CouponIssueException.class)
                .satisfies(ex -> assertThat(((CouponIssueException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.REDIS_CONNECTION_FAILED));
    }

    @Test
    @DisplayName("tryPush 호출 시 올바른 Redis 키와 인자가 Lua 스크립트에 전달되는지 검증")
    void tryPush_passesCorrectKeysAndArgs_toLuaScript() {
        // GIVEN
        when(redisTemplate.execute(any(RedisScript.class), eq(EXPECTED_KEYS), eq("100"), eq(EXPECTED_VALUE)))
                .thenReturn(1L);

        // WHEN
        couponRequestRedisQueue.tryPush(TEST_USER_ID, TEST_PROMOTION_ID);

        // THEN: KEYS[1]=큐키, KEYS[2]=카운터키, KEYS[3]=유저가드prefix, ARGV[1]=100, ARGV[2]=userId:promotionId
        verify(redisTemplate).execute(
                any(RedisScript.class),
                eq(Arrays.asList(
                        "coupon:request:queue",
                        "coupon:request:count",
                        "coupon:user:"
                )),
                eq("100"),
                eq("user123:promo456")
        );
    }
}
