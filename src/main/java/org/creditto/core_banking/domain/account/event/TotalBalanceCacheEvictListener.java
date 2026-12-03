package org.creditto.core_banking.domain.account.event;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.creditto.core_banking.global.util.CacheKeyUtil;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 총 잔액이 바뀐 트랜잭션이 커밋된 뒤 총 잔액 캐시를 삭제합니다.
 *
 * <p>커밋 전에 삭제하면, 삭제와 커밋 사이에 들어온 조회가 아직 커밋되지 않은 이전 잔액을 DB에서 읽어
 * 다시 캐싱하기 때문에 커밋 이후에 삭제합니다. 트랜잭션이 롤백되면 잔액도 그대로이므로 삭제하지 않습니다.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TotalBalanceCacheEvictListener {

    private final RedisTemplate<String, Object> redisTemplate;

    /**
     * 커밋 이후 해당 사용자의 총 잔액 캐시를 삭제합니다.
     * 이미 커밋된 거래에 영향을 주지 않도록 Redis 장애로 삭제가 실패해도 예외를 던지지 않고 로그만 남깁니다.
     *
     * @param event 총 잔액이 바뀐 사용자 정보
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void evict(TotalBalanceChangedEvent event) {
        try {
            redisTemplate.delete(CacheKeyUtil.getTotalBalanceKey(event.userId()));
        } catch (RuntimeException e) {
            log.warn("총 잔액 캐시 삭제 실패. userId={}, reason={}", event.userId(), e.getMessage());
        }
    }
}
