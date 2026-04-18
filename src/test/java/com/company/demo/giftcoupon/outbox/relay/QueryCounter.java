package com.company.demo.giftcoupon.outbox.relay;

import net.ttddyy.dsproxy.ExecutionInfo;
import net.ttddyy.dsproxy.QueryInfo;
import net.ttddyy.dsproxy.listener.QueryExecutionListener;
import net.ttddyy.dsproxy.support.ProxyDataSourceBuilder;

import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DataSource를 프록시로 감싸서 쿼리 수 + latency를 측정한다.
 */
public class QueryCounter implements QueryExecutionListener {

    private final AtomicInteger selectCount = new AtomicInteger();
    private final AtomicInteger insertCount = new AtomicInteger();
    private final AtomicInteger updateCount = new AtomicInteger();
    private final AtomicInteger totalCount = new AtomicInteger();

    private final AtomicLong selectNanos = new AtomicLong();
    private final AtomicLong insertNanos = new AtomicLong();
    private final AtomicLong updateNanos = new AtomicLong();
    private final AtomicLong totalNanos = new AtomicLong();

    // 개별 쿼리 latency 기록 (통계용)
    private final List<long[]> selectLatencies = new CopyOnWriteArrayList<>(); // nanos
    private final List<long[]> insertLatencies = new CopyOnWriteArrayList<>();
    private final List<long[]> updateLatencies = new CopyOnWriteArrayList<>();

    private final List<int[]> timeline = new CopyOnWriteArrayList<>();
    private long startTimeMs;

    public DataSource wrap(DataSource original) {
        return ProxyDataSourceBuilder.create(original)
                .listener(this)
                .name("query-counter")
                .build();
    }

    @Override
    public void beforeQuery(ExecutionInfo execInfo, List<QueryInfo> queryInfoList) {
    }

    @Override
    public void afterQuery(ExecutionInfo execInfo, List<QueryInfo> queryInfoList) {
        long elapsedNanos = execInfo.getElapsedTime() * 1_000_000; // ms → ns

        for (QueryInfo qi : queryInfoList) {
            String sql = qi.getQuery().trim().toUpperCase();
            totalCount.incrementAndGet();
            totalNanos.addAndGet(elapsedNanos);

            if (sql.startsWith("SELECT")) {
                selectCount.incrementAndGet();
                selectNanos.addAndGet(elapsedNanos);
                selectLatencies.add(new long[]{elapsedNanos});
            } else if (sql.startsWith("INSERT")) {
                insertCount.incrementAndGet();
                insertNanos.addAndGet(elapsedNanos);
                insertLatencies.add(new long[]{elapsedNanos});
            } else if (sql.startsWith("UPDATE")) {
                updateCount.incrementAndGet();
                updateNanos.addAndGet(elapsedNanos);
                updateLatencies.add(new long[]{elapsedNanos});
            }
        }
    }

    public void reset() {
        selectCount.set(0); insertCount.set(0); updateCount.set(0); totalCount.set(0);
        selectNanos.set(0); insertNanos.set(0); updateNanos.set(0); totalNanos.set(0);
        selectLatencies.clear(); insertLatencies.clear(); updateLatencies.clear();
        timeline.clear();
        startTimeMs = System.currentTimeMillis();
    }

    public void snapshot() {
        int sec = (int) ((System.currentTimeMillis() - startTimeMs) / 1000);
        timeline.add(new int[]{sec, selectCount.get(), insertCount.get(), updateCount.get(), totalCount.get()});
    }

    public int getSelectCount() { return selectCount.get(); }
    public int getInsertCount() { return insertCount.get(); }
    public int getUpdateCount() { return updateCount.get(); }
    public int getTotalCount() { return totalCount.get(); }
    public List<int[]> getTimeline() { return timeline; }

    public void print() {
        System.out.println("[쿼리 수 & latency]");
        printLine("SELECT", selectCount.get(), selectNanos.get(), selectLatencies);
        printLine("INSERT", insertCount.get(), insertNanos.get(), insertLatencies);
        printLine("UPDATE", updateCount.get(), updateNanos.get(), updateLatencies);
        System.out.printf("  %-10s %4d회  총 %8.3fms%n", "총 쿼리", totalCount.get(), ns2ms(totalNanos.get()));
        System.out.println();

        if (!timeline.isEmpty()) {
            System.out.println("[초별 누적 쿼리]");
            System.out.println("  초   SELECT  INSERT  UPDATE  총 쿼리");
            for (int[] snap : timeline) {
                System.out.printf("  %2d초  %4d    %4d    %4d    %4d%n",
                        snap[0], snap[1], snap[2], snap[3], snap[4]);
            }
            System.out.println();
        }
    }

    private void printLine(String type, int count, long totalNs, List<long[]> latencies) {
        if (count == 0) {
            System.out.printf("  %-10s %4d회%n", type, 0);
            return;
        }

        long[] sorted = latencies.stream().mapToLong(a -> a[0]).sorted().toArray();
        double avg = ns2ms(totalNs) / count;
        double min = ns2ms(sorted[0]);
        double max = ns2ms(sorted[sorted.length - 1]);
        double p50 = ns2ms(sorted[(int) (sorted.length * 0.50)]);
        double p99 = ns2ms(sorted[Math.min((int) (sorted.length * 0.99), sorted.length - 1)]);

        System.out.printf("  %-10s %4d회  총 %8.3fms  avg %7.3fms  min %7.3fms  p50 %7.3fms  p99 %7.3fms  max %7.3fms%n",
                type, count, ns2ms(totalNs), avg, min, p50, p99, max);
    }

    private double ns2ms(long nanos) { return nanos / 1_000_000.0; }
}
