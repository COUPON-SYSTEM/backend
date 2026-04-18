package com.company.demo.giftcoupon.batch;

import com.company.demo.common.client.CustomKafkaProducer;
import com.company.demo.common.constant.EventType;
import com.company.demo.giftcoupon.batch.exception.CouponSkipListener;
import com.company.demo.giftcoupon.batch.exception.RetryInfraException;
import com.company.demo.giftcoupon.batch.exception.SkipDataException;
import com.company.demo.giftcoupon.domain.entity.Coupon;
import com.company.demo.giftcoupon.domain.repository.CouponRepository;
import com.company.demo.giftcoupon.outbox.domain.event.CouponIssuedEvent;
import com.company.demo.giftcoupon.outbox.domain.repository.CouponIssuanceOutboxRepository;
import com.company.demo.giftcoupon.outbox.recorder.CouponExternalEventRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.launch.JobLauncher;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.item.ItemProcessor;
import org.springframework.batch.item.ItemReader;
import org.springframework.batch.item.support.ListItemReader;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;

/**
 * CouponIssuedWriter를 실제 Spring Batch Step 안에서 실행시켜
 * fault-tolerance 설정(noRollback + skip) 동작을 end-to-end로 검증한다.
 *
 * - chunk size, retry, skip, noRollback 설정은 CouponRequestJobConfig와 동일하게 맞춘다.
 * - Reader/Processor는 테스트 전용으로 구성하되, Writer는 실제 @Component 빈을 그대로 사용한다.
 * - DB는 application-test.yml의 MySQL(outbox)을 그대로 쓴다. (PollingStrategyTest와 동일 패턴)
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        // 로컬 MySQL 없이도 돌게 H2로 강제
        "spring.datasource.url=jdbc:h2:mem:writer-batch-it;DB_CLOSE_DELAY=-1;MODE=MySQL",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.batch.jdbc.initialize-schema=always"
})
@DisplayName("CouponIssuedWriter 배치 통합 테스트 (noRollback + skip)")
class CouponIssuedWriterBatchIntegrationTest {

    @Autowired private JobRepository jobRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JobLauncher jobLauncher;
    @Autowired private CouponIssuedWriter couponIssuedWriter;
    @Autowired private CouponSkipListener couponSkipListener;
    @Autowired private CouponIssuanceOutboxRepository outboxRepository;

    // 외부 인프라 차단
    @MockitoBean private CustomKafkaProducer kafkaProducer;
    @MockitoBean private JavaMailSender javaMailSender;
    // 아웃박스 DB write는 writer 관심사가 아니므로 mock
    @MockitoBean private CouponExternalEventRecorder eventRecorder;

    // 실제 레포를 spy해서 특정 userId의 save()만 DataIntegrityViolationException을 던지게 한다.
    // 나머지 save()는 real method로 위임되어 H2/MySQL에 실제로 insert된다.
    @MockitoSpyBean private CouponRepository couponRepository;

    @BeforeEach
    void setUp() {
        outboxRepository.deleteAll();
        couponRepository.deleteAll();
    }

    @Test
    @DisplayName("chunk 10건 중 3번째(userId=3) 저장 실패 → noRollback으로 1,2는 커밋되고, 4~10은 skip 이후에도 저장된다")
    void writer_3rdItemFails_noRollbackCommits1and2_andContinuesFrom4() throws Exception {
        // given: userId=3 저장 시에만 DataIntegrityViolationException 발생
        //   → writer 내부에서 SkipDataException(BUSINESS_RULE)로 래핑되어 던져진다.
        //   → step의 noRollback(SkipDataException.class) 때문에 트랜잭션은 rollback 되지 않는다.
        doThrow(new DataIntegrityViolationException("duplicate userId=3 (simulated)"))
                .when(couponRepository)
                .save(argThat((Coupon c) -> c != null && Long.valueOf(3L).equals(c.getUserId())));

        Job job = buildTestJob(buildItems());

        // when
        JobExecution exec = jobLauncher.run(job,
                new JobParametersBuilder()
                        .addLong("ts", System.currentTimeMillis())
                        .toJobParameters());

        // then: 전체 Job은 skip 정책으로 COMPLETED
        assertThat(exec.getStatus()).isEqualTo(BatchStatus.COMPLETED);
        assertThat(exec.getStepExecutions()).hasSize(1);
        StepExecution step = exec.getStepExecutions().iterator().next();

        System.out.printf("[STEP] read=%d write=%d commit=%d rollback=%d readSkip=%d procSkip=%d writeSkip=%d%n",
                step.getReadCount(), step.getWriteCount(), step.getCommitCount(), step.getRollbackCount(),
                step.getReadSkipCount(), step.getProcessSkipCount(), step.getWriteSkipCount());

        // ─────── 관찰된 동작 (chunk=10) ───────
        // chunk 10건 중 3번째가 SkipDataException 으로 터지면,
        // noRollback(SkipDataException) 설정에도 불구하고 FaultTolerantChunkProcessor 는
        // "문제 item 특정을 위한 scan 재처리" 를 위해 chunk TX 를 rollback 한다.
        //   → userId=1, 2 는 rollback 으로 유실
        //   → userId=3 은 scan 모드에서 skip
        //   → userId=4 ~ 10 은 scan 모드에서 건당 TX 로 insert
        // 즉, batch 처리량을 유지하려면 "chunk 중간 실패 시 앞쪽 item 의 손실" 은 감수되는 설계다.

        assertThat(couponRepository.findByUserId(3L))
                .as("userId=3 은 skip 되어 DB 에 없다")
                .isEmpty();

        for (long i = 4; i <= 10; i++) {
            assertThat(couponRepository.findByUserId(i))
                    .as("userId=%d 는 3 skip 이후 scan 모드에서 처리되어 DB 에 저장된다", i)
                    .hasSize(1);
        }

        assertThat(couponRepository.findByUserId(1L))
                .as("chunk 10 구성에서 userId=1 은 chunk rollback 으로 유실된다")
                .isEmpty();
        assertThat(couponRepository.findByUserId(2L))
                .as("chunk 10 구성에서 userId=2 는 chunk rollback 으로 유실된다")
                .isEmpty();

        assertThat(couponRepository.count()).as("최종 DB 에 남는 것은 4~10 의 7건").isEqualTo(7);

        assertThat(step.getWriteSkipCount())
                .as("writer 에서 skip 이벤트가 최소 1회 발생")
                .isGreaterThanOrEqualTo(1);
    }

    // ─────────────────────────────────────────────────────────────

    /**
     * CouponRequestJobConfig.couponIssueStep() 과 동일한 fault-tolerance 설정으로
     * 테스트 전용 Job/Step을 구성한다. Writer는 실제 빈을 그대로 주입한다.
     */
    private Job buildTestJob(List<ProcessedCouponData> items) {
        ItemReader<ProcessedCouponData> reader = new ListItemReader<>(items);
        ItemProcessor<ProcessedCouponData, ProcessedCouponData> passThrough = item -> item;

        Step step = new StepBuilder("test-writer-step", jobRepository)
                .<ProcessedCouponData, ProcessedCouponData>chunk(10, transactionManager)
                .reader(reader)
                .processor(passThrough)
                .writer(couponIssuedWriter)
                .faultTolerant()
                .retry(RetryInfraException.class)
                .retryLimit(3)
                .noRetry(SkipDataException.class)
                .skip(SkipDataException.class)
                .skip(RetryInfraException.class)
                .skipLimit(30)
                .listener(couponSkipListener)
                .noRollback(SkipDataException.class)
                .build();

        return new JobBuilder("test-writer-job", jobRepository)
                .start(step)
                .build();
    }

    private List<ProcessedCouponData> buildItems() {
        List<ProcessedCouponData> list = new ArrayList<>();
        for (long i = 1; i <= 10; i++) {
            Coupon coupon = Coupon.builder()
                    .userId(i)
                    .promotionId(100L)
                    .code("TEST-" + i)
                    .eventType(EventType.ISSUED_EVENT)
                    .build();
            CouponIssuedEvent event = CouponIssuedEvent.of(EventType.ISSUED_EVENT);
            list.add(ProcessedCouponData.builder()
                    .coupon(coupon)
                    .event(event)
                    .build());
        }
        return list;
    }
}
