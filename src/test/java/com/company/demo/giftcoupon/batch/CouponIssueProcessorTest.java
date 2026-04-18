package com.company.demo.giftcoupon.batch;

import com.company.demo.common.constant.EventType;
import com.company.demo.common.response.error.ErrorCode;
import com.company.demo.giftcoupon.batch.exception.SkipDataException;
import com.company.demo.giftcoupon.domain.entity.Coupon;
import com.company.demo.giftcoupon.service.CouponIssueService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("CouponIssueProcessor 단위 테스트")
class CouponIssueProcessorTest {

    @Mock
    private CouponIssueService couponIssueService;

    @InjectMocks
    private CouponIssueProcessor processor;

    @Test
    @DisplayName("정상 입력 시 ProcessedCouponData를 반환한다")
    void process_success_returnsProcessedCouponData() throws Exception {
        CouponIssueInput input = new CouponIssueInput("123", "456");
        Coupon coupon = Coupon.builder()
                .userId(123L)
                .promotionId(456L)
                .code("안녕하세요")
                .eventType(EventType.ISSUED_EVENT)
                .build();

        when(couponIssueService.issueCoupon("123", "456")).thenReturn(coupon);

        ProcessedCouponData result = processor.process(input);

        assertThat(result).isNotNull();
        assertThat(result.coupon()).isEqualTo(coupon);
        assertThat(result.coupon().getUserId()).isEqualTo(123L);
        assertThat(result.coupon().getPromotionId()).isEqualTo(456L);
        assertThat(result.event()).isNotNull();
        assertThat(result.event().eventType()).isEqualTo(EventType.ISSUED_EVENT);
        assertThat(result.event().eventId()).isNotBlank();
    }

    @Test
    @DisplayName("IllegalArgumentException 발생 시 SkipDataException(BUSINESS_RULE)으로 변환")
    void process_throwsSkipDataException_whenIllegalArgument() {
        CouponIssueInput input = new CouponIssueInput("invalid", "456");

        when(couponIssueService.issueCoupon("invalid", "456"))
                .thenThrow(new IllegalArgumentException("invalid userId"));

        assertThatThrownBy(() -> processor.process(input))
                .isInstanceOf(SkipDataException.class)
                .satisfies(ex -> assertThat(((SkipDataException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.BUSINESS_RULE));
    }

    @Test
    @DisplayName("SkipDataException은 그대로 전파된다")
    void process_rethrowsSkipDataException() {
        CouponIssueInput input = new CouponIssueInput("123", "456");

        when(couponIssueService.issueCoupon("123", "456"))
                .thenThrow(new SkipDataException(ErrorCode.INVALID_FORMAT));

        assertThatThrownBy(() -> processor.process(input))
                .isInstanceOf(SkipDataException.class)
                .satisfies(ex -> assertThat(((SkipDataException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.INVALID_FORMAT));
    }

    @Test
    @DisplayName("예상치 못한 예외는 그대로 전파된다")
    void process_rethrowsUnexpectedException() {
        CouponIssueInput input = new CouponIssueInput("123", "456");

        when(couponIssueService.issueCoupon("123", "456"))
                .thenThrow(new RuntimeException("unexpected DB error"));

        assertThatThrownBy(() -> processor.process(input))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("unexpected DB error");
    }

    @Test
    @DisplayName("30건 중 23번째에서 IllegalArgumentException → SkipDataException (skip 대상)")
    void process_23rdItem_throwsSkipDataException() throws Exception {
        // 1~22, 24~30번째: 정상
        for (int i = 1; i <= 30; i++) {
            String userId = String.valueOf(i);
            if (i == 23) {
                when(couponIssueService.issueCoupon(userId, "1"))
                        .thenThrow(new IllegalArgumentException("invalid userId: 23"));
            } else {
                when(couponIssueService.issueCoupon(userId, "1"))
                        .thenReturn(Coupon.builder()
                                .userId((long) i).promotionId(1L)
                                .code("coupon").eventType(EventType.ISSUED_EVENT).build());
            }
        }

        // 1~22번째: 정상 처리
        for (int i = 1; i <= 22; i++) {
            ProcessedCouponData result = processor.process(new CouponIssueInput(String.valueOf(i), "1"));
            assertThat(result).isNotNull();
            assertThat(result.coupon().getUserId()).isEqualTo(i);
        }

        // 23번째: SkipDataException (배치 프레임워크가 skip 처리)
        assertThatThrownBy(() -> processor.process(new CouponIssueInput("23", "1")))
                .isInstanceOf(SkipDataException.class)
                .satisfies(ex -> assertThat(((SkipDataException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.BUSINESS_RULE));

        // 24~30번째: skip 이후 정상 계속 처리
        for (int i = 24; i <= 30; i++) {
            ProcessedCouponData result = processor.process(new CouponIssueInput(String.valueOf(i), "1"));
            assertThat(result).isNotNull();
            assertThat(result.coupon().getUserId()).isEqualTo(i);
        }
    }
}
