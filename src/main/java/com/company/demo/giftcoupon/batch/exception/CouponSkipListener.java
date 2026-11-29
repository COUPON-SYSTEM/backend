package com.company.demo.giftcoupon.batch.exception;

import com.company.demo.giftcoupon.batch.CouponIssueInput;
import com.company.demo.giftcoupon.batch.ProcessedCouponData;
import com.company.demo.giftcoupon.batch.retry.CouponIssueRetryQueue;
import com.company.demo.giftcoupon.domain.entity.Coupon;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.batch.core.annotation.OnSkipInProcess;
import org.springframework.batch.core.annotation.OnSkipInRead;
import org.springframework.batch.core.annotation.OnSkipInWrite;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class CouponSkipListener {

    private final CouponIssueRetryQueue retryQueue;

    @OnSkipInRead
    public void onSkipInRead(Throwable t) {
        log.warn("[SKIP][READ] {}", t.toString(), t);
    }

    @OnSkipInProcess
    public void onSkipInProcess(CouponIssueInput item, Throwable t) {
        log.warn("[SKIP][PROCESS] item={}, err={}", item, t.toString(), t);
    }

    @OnSkipInWrite
    public void onSkipInWrite(ProcessedCouponData item, Throwable t) {
        log.warn("[SKIP][WRITE] item={}, err={}", item, t.toString(), t);

        // RetryInfraException 은 retry 대상이므로, 여기까지 왔다는 것은 retryLimit(3)을 모두 소진했다는 뜻.
        // DB 가 안 돼서 실패한 건이므로 DB 가 아닌 Redis 지연 큐에 맡긴다.
        if (!(t instanceof RetryInfraException)) {
            return; // 데이터 오류 / 중복 발급은 다시 해도 똑같이 실패하므로 로그만
        }

        Coupon coupon = item.coupon();
        try {
            long attempt = retryQueue.scheduleRetry(coupon.getUserId(), coupon.getPromotionId());
            if (attempt < 0) {
                log.error("[SKIP][WRITE] 최대 재시도 초과 → DEAD 리스트. userId={}, promotionId={}",
                        coupon.getUserId(), coupon.getPromotionId());
            } else {
                log.warn("[SKIP][WRITE] Redis 지연 큐에 재시도 등록 ({}회째 실패). userId={}, promotionId={}",
                        attempt, coupon.getUserId(), coupon.getPromotionId());
            }
        } catch (Exception e) {
            // DB 와 Redis 가 동시에 안 되는 경우. 이 로그가 마지막 기록이므로 복구에 필요한 값을 반드시 남긴다
            log.error("[SKIP][WRITE][LOST] 재시도 등록 실패. 수동 복구 필요 userId={}, promotionId={}",
                    coupon.getUserId(), coupon.getPromotionId(), e);
        }
    }
}
