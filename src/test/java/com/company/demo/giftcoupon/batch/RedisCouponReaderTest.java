package com.company.demo.giftcoupon.batch;

import com.company.demo.common.constant.RedisKey;
import com.company.demo.common.response.error.ErrorCode;
import com.company.demo.giftcoupon.batch.exception.RetryInfraException;
import com.company.demo.giftcoupon.batch.exception.SkipDataException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("RedisCouponReader 단위 테스트")
class RedisCouponReaderTest {

    @Mock
    private RedisTemplate<String, String> redisTemplate;

    private RedisCouponReader reader;

    @BeforeEach
    void setUp() throws Exception {
        reader = new RedisCouponReader(redisTemplate);
        reader.initLuaScript();
    }

    @Test
    @DisplayName("정상 데이터를 읽으면 CouponIssueInput으로 파싱된다")
    void read_success_parsesCouponIssueInput() throws Exception {
        when(redisTemplate.execute(any(RedisScript.class), eq(Collections.singletonList(RedisKey.COUPON_REQUEST_QUEUE_KEY)), eq("10")))
                .thenReturn(List.of("user1:promo1", "user2:promo2"));

        CouponIssueInput first = reader.read();
        assertThat(first).isNotNull();
        assertThat(first.getUserId()).isEqualTo("user1");
        assertThat(first.getPromotionId()).isEqualTo("promo1");

        CouponIssueInput second = reader.read();
        assertThat(second).isNotNull();
        assertThat(second.getUserId()).isEqualTo("user2");
        assertThat(second.getPromotionId()).isEqualTo("promo2");
    }

    @Test
    @DisplayName("버퍼를 모두 소진하면 Redis에서 다시 pop한다")
    void read_refetchesFromRedis_whenBufferExhausted() throws Exception {
        // 첫 번째 pop: 1건
        when(redisTemplate.execute(any(RedisScript.class), eq(Collections.singletonList(RedisKey.COUPON_REQUEST_QUEUE_KEY)), eq("10")))
                .thenReturn(List.of("user1:promo1"))
                .thenReturn(List.of("user2:promo2"));

        CouponIssueInput first = reader.read();
        assertThat(first.getUserId()).isEqualTo("user1");

        // 버퍼 소진 -> 두 번째 pop 호출
        CouponIssueInput second = reader.read();
        assertThat(second.getUserId()).isEqualTo("user2");
    }

    @Test
    @DisplayName("큐가 비어있으면 null을 반환한다 (Step 종료 신호)")
    void read_returnsNull_whenQueueEmpty() throws Exception {
        when(redisTemplate.execute(any(RedisScript.class), eq(Collections.singletonList(RedisKey.COUPON_REQUEST_QUEUE_KEY)), eq("10")))
                .thenReturn(Collections.emptyList());

        assertThat(reader.read()).isNull();
    }

    @Test
    @DisplayName("Lua 스크립트 결과가 null이면 null을 반환한다")
    void read_returnsNull_whenScriptReturnsNull() throws Exception {
        when(redisTemplate.execute(any(RedisScript.class), eq(Collections.singletonList(RedisKey.COUPON_REQUEST_QUEUE_KEY)), eq("10")))
                .thenReturn(null);

        assertThat(reader.read()).isNull();
    }

    @Test
    @DisplayName("잘못된 포맷(콜론 없음)이면 SkipDataException 발생")
    void read_throwsSkipDataException_whenInvalidFormat() {
        when(redisTemplate.execute(any(RedisScript.class), eq(Collections.singletonList(RedisKey.COUPON_REQUEST_QUEUE_KEY)), eq("10")))
                .thenReturn(List.of("invalidDataWithoutColon"));

        assertThatThrownBy(() -> reader.read())
                .isInstanceOf(SkipDataException.class)
                .satisfies(ex -> assertThat(((SkipDataException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.INVALID_FORMAT));
    }

    @Test
    @DisplayName("콜론이 2개 이상이면 SkipDataException 발생")
    void read_throwsSkipDataException_whenTooManyColons() {
        when(redisTemplate.execute(any(RedisScript.class), eq(Collections.singletonList(RedisKey.COUPON_REQUEST_QUEUE_KEY)), eq("10")))
                .thenReturn(List.of("user1:promo1:extra"));

        assertThatThrownBy(() -> reader.read())
                .isInstanceOf(SkipDataException.class);
    }

    @Test
    @DisplayName("Redis 연결 실패 시 RetryInfraException(REDIS_CONNECTION_FAILED) 발생")
    void read_throwsRetryInfraException_whenRedisConnectionFails() {
        when(redisTemplate.execute(any(RedisScript.class), eq(Collections.singletonList(RedisKey.COUPON_REQUEST_QUEUE_KEY)), eq("10")))
                .thenThrow(new RedisConnectionFailureException("connection refused"));

        assertThatThrownBy(() -> reader.read())
                .isInstanceOf(RetryInfraException.class)
                .satisfies(ex -> assertThat(((RetryInfraException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.REDIS_CONNECTION_FAILED));
    }

    @Test
    @DisplayName("예상치 못한 예외 시 RetryInfraException(COUPON_REDIS_FAILED) 발생")
    void read_throwsRetryInfraException_whenUnexpectedError() {
        when(redisTemplate.execute(any(RedisScript.class), eq(Collections.singletonList(RedisKey.COUPON_REQUEST_QUEUE_KEY)), eq("10")))
                .thenThrow(new RuntimeException("unexpected"));

        assertThatThrownBy(() -> reader.read())
                .isInstanceOf(RetryInfraException.class)
                .satisfies(ex -> assertThat(((RetryInfraException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.COUPON_REDIS_FAILED));
    }
}
