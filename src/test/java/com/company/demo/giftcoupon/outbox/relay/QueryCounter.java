package com.company.demo.giftcoupon.outbox.relay;

import net.ttddyy.dsproxy.ExecutionInfo;
import net.ttddyy.dsproxy.QueryInfo;
import net.ttddyy.dsproxy.listener.QueryExecutionListener;
import net.ttddyy.dsproxy.support.ProxyDataSourceBuilder;

import javax.sql.DataSource;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DataSource를 프록시로 감싸서 실행된 쿼리 수를 카운팅한다.
 * 이 애플리케이션에서 보낸 쿼리만 정확히 잡힌다.
 */
public class QueryCounter implements QueryExecutionListener {

    private final AtomicInteger selectCount = new AtomicInteger();
    private final AtomicInteger insertCount = new AtomicInteger();
    private final AtomicInteger updateCount = new AtomicInteger();
    private final AtomicInteger totalCount = new AtomicInteger();
    private final List<int[]> timeline = new CopyOnWriteArrayList<>(); // [초, select, insert, update, total]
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
        for (QueryInfo qi : queryInfoList) {
            String sql = qi.getQuery().trim().toUpperCase();
            totalCount.incrementAndGet();
            if (sql.startsWith("SELECT")) selectCount.incrementAndGet();
            else if (sql.startsWith("INSERT")) insertCount.incrementAndGet();
            else if (sql.startsWith("UPDATE")) updateCount.incrementAndGet();
        }
    }

    public void reset() {
        selectCount.set(0);
        insertCount.set(0);
        updateCount.set(0);
        totalCount.set(0);
        timeline.clear();
        startTimeMs = System.currentTimeMillis();
    }

    /** 현재 시점 스냅샷을 타임라인에 기록 */
    public void snapshot() {
        int sec = (int) ((System.currentTimeMillis() - startTimeMs) / 1000);
        timeline.add(new int[]{sec, selectCount.get(), insertCount.get(), updateCount.get(), totalCount.get()});
    }

    public int getSelectCount() { return selectCount.get(); }
    public int getInsertCount() { return insertCount.get(); }
    public int getUpdateCount() { return updateCount.get(); }
    public int getTotalCount() { return totalCount.get(); }

    public void print() {
        System.out.println("[쿼리 수]");
        System.out.println("  SELECT: " + selectCount.get() + "회");
        System.out.println("  INSERT: " + insertCount.get() + "회");
        System.out.println("  UPDATE: " + updateCount.get() + "회");
        System.out.println("  총 쿼리: " + totalCount.get() + "회");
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

    public List<int[]> getTimeline() { return timeline; }
}
