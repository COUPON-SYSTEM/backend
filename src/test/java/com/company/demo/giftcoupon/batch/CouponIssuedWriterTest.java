package com.company.demo.giftcoupon.batch;

import com.company.demo.common.constant.EventType;
import com.company.demo.common.response.error.ErrorCode;
import com.company.demo.giftcoupon.batch.exception.RetryInfraException;
import com.company.demo.giftcoupon.batch.exception.SkipDataException;
import com.company.demo.giftcoupon.domain.entity.Coupon;
import com.company.demo.giftcoupon.domain.repository.CouponRepository;
import com.company.demo.giftcoupon.outbox.domain.event.CouponIssuedEvent;
import com.company.demo.giftcoupon.outbox.recorder.CouponExternalEventRecorder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.batch.item.Chunk;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;

import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("CouponIssuedWriter 단위 테스트")
class CouponIssuedWriterTest {

    @Mock
    private CouponRepository couponRepository;

    @Mock
    private ApplicationEventPublisher applicationEventPublisher;

    @Mock
    private CouponExternalEventRecorder eventRecorder;

    @InjectMocks
    private CouponIssuedWriter writer;

    private ProcessedCouponData createTestData(Long userId, Long promotionId) {
        Coupon coupon = Coupon.builder()
                .id(1L)
                .userId(userId)
                .promotionId(promotionId)
                .code("안녕하세요")
                .eventType(EventType.ISSUED_EVENT)
                .build();

        CouponIssuedEvent event = CouponIssuedEvent.of(EventType.ISSUED_EVENT);

        return ProcessedCouponData.builder()
                .coupon(coupon)
                .event(event)
                .build();
    }

    /**
     * Writer 내부에서 TransactionSynchronizationManager.registerSynchronization()을 호출하므로
     * 테스트에서 트랜잭션 동기화를 수동 활성화/비활성화한다.
     */
    private void withTransactionSync(Runnable action) throws Exception {
        TransactionSynchronizationManager.initSynchronization();
        try {
            action.run();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("정상적으로 DB 저장 + 아웃박스 기록이 수행된다")
    void write_success_savesAndRecords() throws Exception {
        ProcessedCouponData data = createTestData(1L, 100L);
        Chunk<ProcessedCouponData> chunk = new Chunk<>(data);

        withTransactionSync(() -> writer.write(chunk));

        verify(couponRepository, times(1)).save(data.coupon());
        verify(eventRecorder, times(1)).record(any());
    }

    @Test
    @DisplayName("여러 건의 chunk를 처리하면 각각 저장 + 기록된다")
    void write_multipleItems_savesEach() throws Exception {
        ProcessedCouponData data1 = createTestData(1L, 100L);
        ProcessedCouponData data2 = createTestData(2L, 100L);
        ProcessedCouponData data3 = createTestData(3L, 100L);
        Chunk<ProcessedCouponData> chunk = new Chunk<>(data1, data2, data3);

        withTransactionSync(() -> writer.write(chunk));

        verify(couponRepository, times(3)).save(any(Coupon.class));
        verify(eventRecorder, times(3)).record(any());
    }

    @Test
    @DisplayName("DB 유니크 제약 위반 시 SkipDataException(BUSINESS_RULE) 발생")
    void write_throwsSkipDataException_whenDataIntegrityViolation() {
        ProcessedCouponData data = createTestData(1L, 100L);
        Chunk<ProcessedCouponData> chunk = new Chunk<>(data);

        when(couponRepository.save(any())).thenThrow(new DataIntegrityViolationException("duplicate"));

        assertThatThrownBy(() -> writer.write(chunk))
                .isInstanceOf(SkipDataException.class)
                .satisfies(ex -> assertThat(((SkipDataException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.BUSINESS_RULE));
    }

    @Test
    @DisplayName("DB 접근 오류 시 RetryInfraException(DB_CONNECTION_FAILED) 발생")
    void write_throwsRetryInfraException_whenDataAccessException() {
        ProcessedCouponData data = createTestData(1L, 100L);
        Chunk<ProcessedCouponData> chunk = new Chunk<>(data);

        when(couponRepository.save(any())).thenThrow(new DataAccessResourceFailureException("connection lost"));

        assertThatThrownBy(() -> writer.write(chunk))
                .isInstanceOf(RetryInfraException.class)
                .satisfies(ex -> assertThat(((RetryInfraException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.DB_CONNECTION_FAILED));
    }

    @Test
    @DisplayName("아웃박스 기록 실패 시에도 예외가 전파된다")
    void write_throwsException_whenEventRecorderFails() {
        ProcessedCouponData data = createTestData(1L, 100L);
        Chunk<ProcessedCouponData> chunk = new Chunk<>(data);

        doThrow(new RuntimeException("serialization error")).when(eventRecorder).record(any());

        assertThatThrownBy(() -> writer.write(chunk))
                .isInstanceOf(RuntimeException.class);

        // DB 저장은 호출되었어야 한다
        verify(couponRepository, times(1)).save(any());
    }
}
