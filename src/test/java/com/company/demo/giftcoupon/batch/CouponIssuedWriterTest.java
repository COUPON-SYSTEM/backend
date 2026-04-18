package com.company.demo.giftcoupon.batch;

import com.company.demo.common.constant.EventType;
import com.company.demo.common.response.error.ErrorCode;
import com.company.demo.giftcoupon.batch.exception.RetryInfraException;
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

import java.util.ArrayList;
import java.util.List;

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

    @Test
    @DisplayName("정상적으로 DB 저장 + 아웃박스 기록 + 이벤트 발행이 수행된다")
    void write_success_savesAndRecordsAndPublishes() {
        ProcessedCouponData data = createTestData(1L, 100L);
        Chunk<ProcessedCouponData> chunk = new Chunk<>(data);

        writer.write(chunk);

        verify(couponRepository, times(1)).save(data.coupon());
        verify(eventRecorder, times(1)).record(any());
        // writer 는 List 로 1회만 publishEvent 호출 → listener 의 AFTER_COMMIT 가 발화 보장
        verify(applicationEventPublisher, times(1)).publishEvent(any(List.class));
    }

    @Test
    @DisplayName("여러 건의 chunk 는 각각 저장·기록되고 List 로 1번만 발행된다")
    void write_multipleItems_savesEachAndPublishesOnce() {
        ProcessedCouponData data1 = createTestData(1L, 100L);
        ProcessedCouponData data2 = createTestData(2L, 100L);
        ProcessedCouponData data3 = createTestData(3L, 100L);
        Chunk<ProcessedCouponData> chunk = new Chunk<>(data1, data2, data3);

        writer.write(chunk);

        verify(couponRepository, times(3)).save(any(Coupon.class));
        verify(eventRecorder, times(3)).record(any());
        // chunk 단위 1회 발행(= listener 에서 List 로 받아 batch 처리)
        verify(applicationEventPublisher, times(1)).publishEvent(any(List.class));
    }

    @Test
    @DisplayName("DB 접근 오류(transient) 시 RetryInfraException(DB_CONNECTION_FAILED) 발생")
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

    @Test
    @DisplayName("chunk 10건 중 3번째에서 DB 접근 오류 → RetryInfraException (retry 대상)")
    void write_3rdItemDbError_throwsRetryInfraException() {
        when(couponRepository.save(any(Coupon.class)))
                .thenReturn(null)
                .thenReturn(null)
                .thenThrow(new DataAccessResourceFailureException("connection lost"));

        List<ProcessedCouponData> items = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            items.add(createTestData((long) i, 100L));
        }

        assertThatThrownBy(() -> writer.write(new Chunk<>(items)))
                .isInstanceOf(RetryInfraException.class)
                .satisfies(ex -> assertThat(((RetryInfraException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.DB_CONNECTION_FAILED));

        // 3번째에서 예외로 종료. 앞 2건은 save 호출됨.
        verify(couponRepository, times(3)).save(any(Coupon.class));
        // 예외로 종료했으므로 publish 는 호출되지 않는다 (TX 도 rollback 됨)
        verify(applicationEventPublisher, never()).publishEvent(any(List.class));
    }
}
