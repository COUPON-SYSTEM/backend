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

import java.util.ArrayList;
import java.util.List;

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

    @Test
    @DisplayName("chunk 10건 중 3번째에서 DB 유니크 위반 → SkipDataException (skip 대상), 앞 2건은 저장됨")
    void write_3rdItemConstraintViolation_throwsSkipDataException() throws Exception {
        // 3번째 save에서 DataIntegrityViolationException 발생
        when(couponRepository.save(any(Coupon.class)))
                .thenReturn(null)  // 1번째 성공
                .thenReturn(null)  // 2번째 성공
                .thenThrow(new DataIntegrityViolationException("duplicate coupon"));  // 3번째 실패

        List<ProcessedCouponData> items = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            items.add(createTestData((long) i, 100L));
        }

        assertThatThrownBy(() -> {
            TransactionSynchronizationManager.initSynchronization();
            try {
                writer.write(new Chunk<>(items));
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }
        })
                .isInstanceOf(SkipDataException.class)
                .satisfies(ex -> assertThat(((SkipDataException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.BUSINESS_RULE));

        // 1, 2번째는 save 호출됨, 3번째에서 터짐
        verify(couponRepository, times(3)).save(any(Coupon.class));
        // 1, 2번째는 outbox record도 호출됨
        verify(eventRecorder, times(2)).record(any());
    }

    @Test
    @DisplayName("chunk 10건 중 3번째에서 DB 접근 오류 → RetryInfraException (retry 대상)")
    void write_3rdItemDbError_throwsRetryInfraException() throws Exception {
        when(couponRepository.save(any(Coupon.class)))
                .thenReturn(null)
                .thenReturn(null)
                .thenThrow(new DataAccessResourceFailureException("connection lost"));

        List<ProcessedCouponData> items = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            items.add(createTestData((long) i, 100L));
        }

        assertThatThrownBy(() -> {
            TransactionSynchronizationManager.initSynchronization();
            try {
                writer.write(new Chunk<>(items));
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }
        })
                .isInstanceOf(RetryInfraException.class)
                .satisfies(ex -> assertThat(((RetryInfraException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.DB_CONNECTION_FAILED));

        // retry 시 배치 프레임워크가 chunk를 다시 실행 → 최대 3회 재시도
        verify(couponRepository, times(3)).save(any(Coupon.class));
    }

    @Test
    @DisplayName("3번째 skip 후 writer가 4~10 을 다시 받으면, 3 을 건너뛰고 7건 모두 정상 저장된다")
    void write_afterSkip_continuesFrom4thItem() throws Exception {
        // given: 1차 호출 — chunk [1..10] 에서 3번째가 터지는 상황을 재현
        when(couponRepository.save(any(Coupon.class)))
                .thenReturn(null)   // userId=1
                .thenReturn(null)   // userId=2
                .thenThrow(new DataIntegrityViolationException("duplicate"))  // userId=3
                // 2차 호출 (4..10) 을 위한 null 반환 (총 7 건)
                .thenReturn(null).thenReturn(null).thenReturn(null).thenReturn(null)
                .thenReturn(null).thenReturn(null).thenReturn(null);

        List<ProcessedCouponData> firstChunk = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            firstChunk.add(createTestData((long) i, 100L));
        }

        // 1차 호출: 3번째에서 SkipDataException
        assertThatThrownBy(() -> {
            TransactionSynchronizationManager.initSynchronization();
            try {
                writer.write(new Chunk<>(firstChunk));
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }).isInstanceOf(SkipDataException.class);

        // 1차 검증: 1, 2는 save 호출됨(= writer 레벨에서 영향 없음), 3번째에서 종료
        verify(couponRepository, times(3)).save(any(Coupon.class));
        verify(eventRecorder, times(2)).record(any());

        // when: 2차 호출 — Spring Batch scan 모드에서 3 을 skip 하고 나머지 4~10 을 writer 에게 다시 넘긴다
        List<ProcessedCouponData> afterSkip = new ArrayList<>();
        for (int i = 4; i <= 10; i++) {
            afterSkip.add(createTestData((long) i, 100L));
        }

        withTransactionSync(() -> writer.write(new Chunk<>(afterSkip)));

        // then: writer 는 예외 없이 7건을 모두 처리한다
        //   · save()   : 1차 3회 + 2차 7회 = 총 10회 중 4~10 의 7회가 이번에 추가됨
        //   · record() : 1차 2회 + 2차 7회 = 총 9회
        verify(couponRepository, times(3 + 7)).save(any(Coupon.class));
        verify(eventRecorder, times(2 + 7)).record(any());
    }
}
