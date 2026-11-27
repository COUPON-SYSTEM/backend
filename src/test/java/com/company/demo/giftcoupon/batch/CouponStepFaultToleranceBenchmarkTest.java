package com.company.demo.giftcoupon.batch;

import ch.qos.logback.classic.Level;
import com.company.demo.common.response.error.ErrorCode;
import com.company.demo.giftcoupon.batch.exception.RetryInfraException;
import com.company.demo.giftcoupon.batch.exception.SkipDataException;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.Job;
import org.springframework.batch.core.JobExecution;
import org.springframework.batch.core.JobParametersBuilder;
import org.springframework.batch.core.Step;
import org.springframework.batch.core.StepExecution;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.launch.support.TaskExecutorJobLauncher;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.JobRepositoryFactoryBean;
import org.springframework.batch.core.step.builder.FaultTolerantStepBuilder;
import org.springframework.batch.core.step.builder.SimpleStepBuilder;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.item.Chunk;
import org.springframework.batch.item.ItemProcessor;
import org.springframework.batch.item.ItemReader;
import org.springframework.batch.item.ItemWriter;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongPredicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * couponIssueStep 에 적용한 skip / retry 정책이 "적용하지 않았을 때" 대비 어느 정도의 이점을 주는지 수치로 비교한다.
 *
 * <h3>측정 방식</h3>
 * <ul>
 *   <li>Step 설정은 {@code CouponRequestJobConfig#couponIssueStep()} 과 동일하게 구성한다
 *       (chunk=10, retry(RetryInfraException) limit 3, skip(SkipDataException, RetryInfraException) limit 30,
 *       noRollback(SkipDataException)). 정책만 바꿔 가며 같은 입력/같은 장애를 넣는다.</li>
 *   <li>Reader 는 Redis LPOP 처럼 "꺼내면 사라지는" 큐다. 그래서 정책 없이 chunk 가 실패하면
 *       그 chunk 에서 이미 꺼낸 item 은 다시 읽을 수 없다(= 유실). 운영의 Lua pop 과 같은 성질이다.</li>
 *   <li>Writer 는 DB 왕복 비용을 busy-spin 으로 흉내 내고, <b>트랜잭션이 commit 된 item 만</b> 저장 완료로 센다.
 *       rollback 된 write 는 저장 건수에 잡히지 않는다.</li>
 *   <li>Job 이 FAILED 되면 운영 스케줄러({@code CouponRequestJobScheduler}, 10초 fixedRate)가 다음 tick 에 재실행하는 것을
 *       흉내 내어 큐가 빌 때까지 다시 돌린다. 실제로 10초를 기다리지는 않고,
 *       {@code 체감 소요시간 = 실측 처리시간 + 실패한 실행 수 × 10초} 로 계산한다.</li>
 *   <li>Spring/MySQL/Redis/Kafka 없이 H2 JobRepository 만 띄우므로 인프라 없이 실행된다.</li>
 * </ul>
 *
 * 결과 표는 로그와 {@code build/reports/skip-retry/*.md} 에 남는다.
 */
@Slf4j
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("couponIssueStep skip/retry 적용 효과 벤치마크")
class CouponStepFaultToleranceBenchmarkTest {

    // ── 운영 설정과 동일한 값 ──
    private static final int CHUNK_SIZE = 10;
    private static final int RETRY_LIMIT = 3;
    private static final int SKIP_LIMIT = 30;
    private static final Duration SCHEDULER_INTERVAL = Duration.ofSeconds(10); // CouponRequestJobScheduler.INTERVAL

    // ── 부하 / 지연 모델 ──
    private static final int TOTAL_ITEMS = 1_000;
    private static final long WRITE_ROUND_TRIP_NANOS = 2_000_000; // write 호출 1번당 DB 왕복 2ms
    private static final long WRITE_PER_ITEM_NANOS = 100_000;     // item 1건당 insert 0.1ms
    private static final long PROCESS_PER_ITEM_NANOS = 50_000;    // processor item 1건당 0.05ms
    private static final int MEASURED_REPEATS = 3;                // 시간은 3회 측정 후 중앙값 사용
    private static final int MAX_RUNS = 200;                      // 무한 재실행 방지

    private static final Path REPORT_DIR = Path.of("build", "reports", "skip-retry");

    private EmbeddedDatabase dataSource;
    private DataSourceTransactionManager txManager;
    private JobRepository jobRepository;
    private TaskExecutorJobLauncher jobLauncher;
    private Level originalRootLevel;

    // ───────────────────────── 정책 ─────────────────────────

    enum Policy {
        NONE("정책 없음", false, false, false),
        RETRY_ONLY("retry 만", true, false, false),
        SKIP_ONLY("skip 만", false, true, true),
        SKIP_RETRY("skip+retry (운영 설정)", true, true, true),
        SKIP_RETRY_WITH_ROLLBACK("skip+retry, noRollback 제거", true, true, false);

        final String label;
        final boolean retry;
        final boolean skip;
        final boolean noRollbackOnDataError;

        Policy(String label, boolean retry, boolean skip, boolean noRollbackOnDataError) {
            this.label = label;
            this.retry = retry;
            this.skip = skip;
            this.noRollbackOnDataError = noRollbackOnDataError;
        }
    }

    /**
     * 장애 프로파일.
     * badData        : processor 에서 SkipDataException(데이터성) 을 던지는 id
     * transientWrite : 처음 write 될 때 1번만 RetryInfraException 을 던지는 id (일시적인 DB 장애)
     * permanentWrite : write 될 때마다 RetryInfraException 을 던지는 id (회복 안 되는 장애)
     */
    record FaultProfile(String name, LongPredicate badData, Set<Long> transientWrite, Set<Long> permanentWrite) {
        long expectedValid() {
            long valid = 0;
            for (long id = 1; id <= TOTAL_ITEMS; id++) if (!badData.test(id)) valid++;
            return valid;
        }
    }

    // ───────────────────────── 테스트 ─────────────────────────

    @BeforeAll
    void setUp() throws Exception {
        // Spring Boot 없이 실행되므로 logback 기본값(DEBUG)이 그대로 적용된다. 로그 출력이 시간 측정을 왜곡하지 않도록 낮춘다.
        ch.qos.logback.classic.Logger root =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        originalRootLevel = root.getLevel();
        root.setLevel(Level.WARN);
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(getClass())).setLevel(Level.INFO);

        dataSource = new EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:org/springframework/batch/core/schema-h2.sql")
                .build();
        txManager = new DataSourceTransactionManager(dataSource);

        JobRepositoryFactoryBean factory = new JobRepositoryFactoryBean();
        factory.setDataSource(dataSource);
        factory.setTransactionManager(txManager);
        factory.afterPropertiesSet();
        jobRepository = factory.getObject();

        jobLauncher = new TaskExecutorJobLauncher();
        jobLauncher.setJobRepository(jobRepository);
        jobLauncher.afterPropertiesSet();

        // JIT 워밍업 (측정에 포함하지 않음)
        FaultProfile warmUp = mixedFaults();
        for (int i = 0; i < 3; i++) {
            runScenario(Policy.SKIP_RETRY, warmUp);
            runScenario(Policy.NONE, warmUp);
        }
    }

    @AfterAll
    void tearDown() {
        if (dataSource != null) dataSource.shutdown();
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME))
                .setLevel(originalRootLevel);
    }

    @Test
    @DisplayName("[1] 데이터 오류 1% + 일시적 DB 오류 5건: 운영 설정은 1회 실행으로 유실 0, 정책 없음은 재실행과 유실 발생")
    void mixedFaults_compareAllPolicies() {
        FaultProfile profile = mixedFaults();
        Map<Policy, Result> r = measure(profile, Policy.NONE, Policy.RETRY_ONLY, Policy.SKIP_ONLY, Policy.SKIP_RETRY);
        report("1-mixed-faults", profile, r);

        Result none = r.get(Policy.NONE);
        Result prod = r.get(Policy.SKIP_RETRY);
        Result retryOnly = r.get(Policy.RETRY_ONLY);

        // 운영 설정: 한 번에 끝나고, 정상 데이터는 전부 저장
        assertThat(prod.firstStatus).isEqualTo(BatchStatus.COMPLETED);
        assertThat(prod.runs).isEqualTo(1);
        assertThat(prod.lost).isZero();
        assertThat(prod.duplicates).isZero();
        assertThat(prod.committed).isEqualTo(profile.expectedValid());
        assertThat(prod.processSkips).isEqualTo(TOTAL_ITEMS - profile.expectedValid());
        assertThat(prod.writeSkips).isZero(); // 일시적 오류는 retry 로 회복되어 skip 까지 가지 않는다
        assertThat(prod.writerFailures).isEqualTo(profile.transientWrite().size());

        // 정책 없음: 장애가 날 때마다 Job 이 실패하고 그 chunk 는 유실
        assertThat(none.firstStatus).isEqualTo(BatchStatus.FAILED);
        assertThat(none.failedRuns).isEqualTo(15); // 데이터 오류 10 + DB 오류 5 → 실패 15번
        assertThat(none.lost).isPositive();
        assertThat(none.effectiveMillis).isGreaterThan(prod.effectiveMillis);

        // retry 만: DB 오류는 회복하지만 데이터 오류 한 건마다 Job 이 실패한다
        assertThat(retryOnly.failedRuns).isEqualTo(10);
        assertThat(retryOnly.lost).isPositive();
    }

    @Test
    @DisplayName("[2] 일시적 DB 오류만 있을 때: retry 는 chunk 를 통째로 다시 쓰고, skip 만 있으면 item 단건 scan 으로 DB 왕복이 늘어난다")
    void transientWriteFaults_retryIsCheaperThanSkipScan() {
        FaultProfile profile = new FaultProfile(
                "일시적 DB 오류 10건 (데이터 오류 없음)",
                id -> false,
                Set.of(15L, 105L, 205L, 305L, 405L, 505L, 605L, 705L, 805L, 905L),
                Set.of());
        Map<Policy, Result> r = measure(profile, Policy.NONE, Policy.SKIP_ONLY, Policy.RETRY_ONLY, Policy.SKIP_RETRY);
        report("2-transient-write-faults", profile, r);

        Result skipOnly = r.get(Policy.SKIP_ONLY);
        Result retryOnly = r.get(Policy.RETRY_ONLY);
        Result prod = r.get(Policy.SKIP_RETRY);

        for (Result each : List.of(skipOnly, retryOnly, prod)) {
            assertThat(each.lost).as(each.policy.label).isZero();
            assertThat(each.runs).as(each.policy.label).isEqualTo(1);
        }
        // retry: 실패 chunk 당 write 2번(실패 1 + 재시도 1). skip-only: 실패 1 + item 10건 단건 write.
        int baseChunks = TOTAL_ITEMS / CHUNK_SIZE;
        assertThat(retryOnly.writerCalls).isEqualTo(baseChunks + profile.transientWrite().size());
        assertThat(skipOnly.writerCalls).isGreaterThan(retryOnly.writerCalls);
        assertThat(skipOnly.commits).isGreaterThan(retryOnly.commits);
    }

    @Test
    @DisplayName("[3] 데이터 오류만 있을 때: noRollback(SkipDataException) 덕분에 chunk 재처리 없이 해당 item 만 걸러진다")
    void dataFaults_noRollbackAvoidsReprocessing() {
        FaultProfile profile = new FaultProfile(
                "데이터 오류 2% (id % 50 == 0)",
                id -> id % 50 == 0,
                Set.of(),
                Set.of());
        Map<Policy, Result> r = measure(profile, Policy.NONE, Policy.SKIP_RETRY_WITH_ROLLBACK, Policy.SKIP_RETRY);
        report("3-data-faults", profile, r);

        Result prod = r.get(Policy.SKIP_RETRY);
        Result withRollback = r.get(Policy.SKIP_RETRY_WITH_ROLLBACK);

        assertThat(prod.lost).isZero();
        assertThat(withRollback.lost).isZero();
        assertThat(prod.rollbacks).isZero();
        assertThat(prod.processorCalls).isEqualTo(TOTAL_ITEMS); // item 당 정확히 1번만 처리
        assertThat(withRollback.rollbacks).isEqualTo(TOTAL_ITEMS / 50);
        assertThat(withRollback.processorCalls).isGreaterThan(prod.processorCalls);
    }

    @Test
    @DisplayName("[4] 회복되지 않는 DB 오류: 운영 설정은 retry 3번 후 해당 item 을 skip → Job 은 성공하지만 그 item 은 저장되지 않는다")
    void permanentWriteFault_isSkippedAndNotPersisted() {
        FaultProfile profile = new FaultProfile(
                "회복 안 되는 DB 오류 3건",
                id -> false,
                Set.of(),
                Set.of(333L, 555L, 777L));
        Map<Policy, Result> r = measure(profile, Policy.NONE, Policy.SKIP_RETRY);
        report("4-permanent-write-faults", profile, r);

        Result prod = r.get(Policy.SKIP_RETRY);
        assertThat(prod.firstStatus).isEqualTo(BatchStatus.COMPLETED);
        assertThat(prod.writeSkips).isEqualTo(3);
        // Redis 에서는 이미 pop 되었고 DB 에는 없다 → skip listener 가 로그만 남기므로 별도 보관이 없으면 유실
        assertThat(prod.lost).isEqualTo(3);
        assertThat(prod.missingIds).containsExactlyInAnyOrder(333L, 555L, 777L);
    }

    private FaultProfile mixedFaults() {
        return new FaultProfile(
                "데이터 오류 1% (id % 100 == 0) + 일시적 DB 오류 5건",
                id -> id % 100 == 0,
                Set.of(55L, 255L, 455L, 655L, 855L),
                Set.of());
    }

    // ───────────────────────── 실행 / 측정 ─────────────────────────

    private Map<Policy, Result> measure(FaultProfile profile, Policy... policies) {
        Map<Policy, Result> results = new LinkedHashMap<>();
        for (Policy policy : policies) {
            List<Result> samples = new ArrayList<>();
            for (int i = 0; i < MEASURED_REPEATS; i++) samples.add(runScenario(policy, profile));
            samples.sort(Comparator.comparingDouble(s -> s.elapsedMillis));
            results.put(policy, samples.get(samples.size() / 2)); // 중앙값 (건수 지표는 매 회 동일)
        }
        return results;
    }

    private Result runScenario(Policy policy, FaultProfile profile) {
        Queue<Long> queue = new ConcurrentLinkedQueue<>();
        for (long id = 1; id <= TOTAL_ITEMS; id++) queue.add(id);

        DestructiveQueueReader reader = new DestructiveQueueReader(queue);
        FakeCouponProcessor processor = new FakeCouponProcessor(profile.badData());
        FakeCouponWriter writer = new FakeCouponWriter(profile.transientWrite(), profile.permanentWrite());

        Result result = new Result(policy);
        String scenarioKey = UUID.randomUUID().toString();
        long start = System.nanoTime();

        // 운영 스케줄러처럼: 큐에 남은 게 있으면 다시 실행
        while (!queue.isEmpty() && result.runs < MAX_RUNS) {
            result.runs++;
            Job job = new JobBuilder("couponIssueBenchmarkJob", jobRepository)
                    .start(buildStep(policy, reader, processor, writer))
                    .build();
            JobExecution execution;
            try {
                execution = jobLauncher.run(job, new JobParametersBuilder()
                        .addString("scenario", scenarioKey)
                        .addLong("run", (long) result.runs)
                        .toJobParameters());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            if (result.runs == 1) result.firstStatus = execution.getStatus();
            if (execution.getStatus() != BatchStatus.COMPLETED) result.failedRuns++;
            for (StepExecution se : execution.getStepExecutions()) {
                result.commits += se.getCommitCount();
                result.rollbacks += se.getRollbackCount();
                result.processSkips += se.getProcessSkipCount();
                result.writeSkips += se.getWriteSkipCount();
            }
        }

        result.elapsedMillis = (System.nanoTime() - start) / 1_000_000.0;
        result.effectiveMillis = result.elapsedMillis + result.failedRuns * (double) SCHEDULER_INTERVAL.toMillis();
        result.expectedValid = profile.expectedValid();
        result.committed = writer.committed.size();
        result.duplicates = writer.duplicates.get();
        result.lost = result.expectedValid - result.committed;
        result.writerCalls = writer.calls.get();
        result.writerFailures = writer.failures.get();
        result.processorCalls = processor.calls.get();
        for (long id = 1; id <= TOTAL_ITEMS; id++) {
            if (!profile.badData().test(id) && !writer.committed.contains(id)) result.missingIds.add(id);
        }
        return result;
    }

    /** CouponRequestJobConfig#couponIssueStep 과 같은 모양으로 구성하고, 정책에 따라 일부만 켠다. */
    private Step buildStep(Policy policy, ItemReader<Long> reader, ItemProcessor<Long, Long> processor, ItemWriter<Long> writer) {
        SimpleStepBuilder<Long, Long> builder = new StepBuilder("couponIssueBenchmarkStep", jobRepository)
                .<Long, Long>chunk(CHUNK_SIZE, txManager)
                .reader(reader)
                .processor(processor)
                .writer(writer);

        if (!policy.retry && !policy.skip) return builder.build();

        FaultTolerantStepBuilder<Long, Long> ft = builder.faultTolerant();
        if (policy.retry) {
            ft.retry(RetryInfraException.class)
              .retryLimit(RETRY_LIMIT)
              .noRetry(SkipDataException.class);
        }
        if (policy.skip) {
            ft.skip(SkipDataException.class)
              .skip(RetryInfraException.class)
              .skipLimit(SKIP_LIMIT);
        }
        if (policy.noRollbackOnDataError) {
            ft.noRollback(SkipDataException.class);
        }
        return ft.build();
    }

    // ───────────────────────── 리포트 ─────────────────────────

    private void report(String name, FaultProfile profile, Map<Policy, Result> results) {
        StringBuilder sb = new StringBuilder();
        sb.append("### ").append(profile.name()).append('\n')
          .append(String.format("item %d건, chunk %d, 정상 item %d건, 재실행 대기 %ds/회%n%n",
                  TOTAL_ITEMS, CHUNK_SIZE, profile.expectedValid(), SCHEDULER_INTERVAL.toSeconds()))
          .append("| 정책 | 실행 수 | 실패 실행 | 저장 | 유실 | 중복 | process skip | write skip | write 호출 | processor 호출 | commit | rollback | 실측(ms) | 체감(ms) | 처리량(건/s, 체감) |\n")
          .append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        for (Result r : results.values()) {
            sb.append(String.format("| %s | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %d | %.1f | %.1f | %.1f |%n",
                    r.policy.label, r.runs, r.failedRuns, r.committed, r.lost, r.duplicates,
                    r.processSkips, r.writeSkips, r.writerCalls, r.processorCalls, r.commits, r.rollbacks,
                    r.elapsedMillis, r.effectiveMillis, r.committed / (r.effectiveMillis / 1000.0)));
        }
        String table = sb.toString();
        log.info("\n{}", table);
        try {
            Files.createDirectories(REPORT_DIR);
            Files.writeString(REPORT_DIR.resolve(name + ".md"), table, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("리포트 파일 저장 실패: {}", e.toString());
        }
    }

    // ───────────────────────── 측정용 컴포넌트 ─────────────────────────

    static final class Result {
        final Policy policy;
        int runs;
        int failedRuns;
        BatchStatus firstStatus;
        long expectedValid;
        long committed;
        long lost;
        int duplicates;
        long processSkips;
        long writeSkips;
        int writerCalls;
        int writerFailures;
        int processorCalls;
        long commits;
        long rollbacks;
        double elapsedMillis;
        double effectiveMillis;
        final List<Long> missingIds = new ArrayList<>();

        Result(Policy policy) {
            this.policy = policy;
        }
    }

    /** Redis LPOP 처럼 한 번 꺼낸 item 은 큐에서 사라진다. */
    static final class DestructiveQueueReader implements ItemReader<Long> {
        private final Queue<Long> queue;

        DestructiveQueueReader(Queue<Long> queue) {
            this.queue = queue;
        }

        @Override
        public Long read() {
            return queue.poll();
        }
    }

    /** CouponIssueProcessor 처럼 비즈니스 규칙 위반은 SkipDataException 으로 던진다. */
    static final class FakeCouponProcessor implements ItemProcessor<Long, Long> {
        private final LongPredicate badData;
        final AtomicInteger calls = new AtomicInteger();

        FakeCouponProcessor(LongPredicate badData) {
            this.badData = badData;
        }

        @Override
        public Long process(Long id) {
            calls.incrementAndGet();
            spin(PROCESS_PER_ITEM_NANOS);
            if (badData.test(id)) throw new SkipDataException(ErrorCode.BUSINESS_RULE);
            return id;
        }
    }

    /** CouponIssuedWriter 처럼 DB 오류는 RetryInfraException 으로 던진다. commit 된 item 만 저장 완료로 센다. */
    static final class FakeCouponWriter implements ItemWriter<Long> {
        private final Set<Long> pendingTransient;
        private final Set<Long> permanent;
        final Set<Long> committed = ConcurrentHashMap.newKeySet();
        final AtomicInteger duplicates = new AtomicInteger();
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger failures = new AtomicInteger();

        FakeCouponWriter(Set<Long> transientFaults, Set<Long> permanentFaults) {
            this.pendingTransient = ConcurrentHashMap.newKeySet();
            this.pendingTransient.addAll(transientFaults);
            this.permanent = permanentFaults;
        }

        @Override
        public void write(Chunk<? extends Long> chunk) {
            calls.incrementAndGet();
            spin(WRITE_ROUND_TRIP_NANOS + WRITE_PER_ITEM_NANOS * chunk.size());

            for (Long id : chunk) {
                if (permanent.contains(id) || pendingTransient.remove(id)) {
                    failures.incrementAndGet();
                    throw new RetryInfraException(ErrorCode.DB_CONNECTION_FAILED);
                }
            }

            List<Long> written = new ArrayList<>(chunk.getItems());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    for (Long id : written) {
                        if (!committed.add(id)) duplicates.incrementAndGet();
                    }
                }
            });
        }
    }

    /** Windows 의 sleep 해상도(최대 ~15ms) 영향을 피하려고 busy-spin 으로 지연을 흉내 낸다. */
    private static void spin(long nanos) {
        long end = System.nanoTime() + nanos;
        while (System.nanoTime() < end) Thread.onSpinWait();
    }
}
