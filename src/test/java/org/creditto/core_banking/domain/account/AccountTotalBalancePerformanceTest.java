package org.creditto.core_banking.domain.account;

import org.creditto.core_banking.domain.account.repository.AccountRepository;
import org.creditto.core_banking.domain.account.service.AccountService;
import org.creditto.core_banking.global.util.CacheKeyUtil;
import org.creditto.core_banking.support.IntegrationTestSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 총 잔액 조회 시간을 DB 합산(user_id 인덱스 없음 / 있음)과 Redis 캐시 조회로 비교합니다.
 *
 * <p>총 잔액 캐시가 조회를 의미 있게 빠르게 하는지 확인해 캐시 유지 여부를 판단하기 위한 측정입니다.
 * DB 합산이 느리게 나오면 원인이 캐시 부재인지 인덱스 부재인지 구분하기 위해 인덱스 유무를 모두 잽니다.</p>
 *
 * <p>실행 시간이 길어 {@code @Tag("performance")}로 분리했고, {@code ./gradlew performanceTest}로만 실행됩니다.</p>
 */
@Tag("performance")
@DisplayName("[성능] 총 잔액 조회 DB 합산 vs 캐시")
class AccountTotalBalancePerformanceTest extends IntegrationTestSupport {

    private static final int USER_COUNT = 10_000;
    private static final int ACCOUNTS_PER_USER = 10;
    private static final long USER_ID_BASE = 900_000_000L; // 다른 테스트 데이터와 겹치지 않는 사용자 ID 범위
    private static final long TARGET_USER_ID = USER_ID_BASE + USER_COUNT / 2; // 측정할 사용자 1명
    private static final int INSERT_CHUNK_SIZE = 1_000;
    private static final int WARM_UP = 200;
    private static final int ITERATIONS = 1_000;
    private static final String INDEX_NAME = "idx_perf_account_user_id";

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private AccountService accountService;

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * 계좌 10만 건(사용자 1만 명 × 10개)에서 한 사용자의 총 잔액 조회 시간을 세 가지 방법으로 측정합니다.
     * 측정 결과는 표준 출력에 남기고, 세 방법이 같은 값을 읽었는지만 검증합니다.
     */
    @Test
    @DisplayName("계좌 10만 건에서 총 잔액 조회 시간을 DB(인덱스 없음/있음)와 캐시로 비교한다")
    void compareTotalBalanceLookup() {
        String cacheKey = CacheKeyUtil.getTotalBalanceKey(TARGET_USER_ID);
        boolean indexCreated = false;

        insertAccounts();
        try {
            // ① 인덱스 없이 DB 합산 (현재 스키마)
            Result noIndex = measure(() -> accountRepository.findAccountSummaryByUserId(TARGET_USER_ID));

            // ② user_id 인덱스 추가 후 같은 쿼리
            jdbcTemplate.execute("CREATE INDEX " + INDEX_NAME + " ON account (user_id)");
            indexCreated = true;
            Result withIndex = measure(() -> accountRepository.findAccountSummaryByUserId(TARGET_USER_ID));

            // ③ 캐시를 채운 뒤 Redis에서 꺼내기 (캐시 적중 시 경로)
            redisTemplate.delete(cacheKey);
            accountService.getTotalBalanceByUserId(TARGET_USER_ID);
            Result cache = measure(() -> redisTemplate.opsForValue().get(cacheKey));

            System.out.printf("%n[성능 측정] 계좌 %,d건 (사용자 %,d명 × %d개), 사용자 1명 조회 %,d회 (예열 %d회 제외)%n",
                    USER_COUNT * ACCOUNTS_PER_USER, USER_COUNT, ACCOUNTS_PER_USER, ITERATIONS, WARM_UP);
            print("① DB 합산 (인덱스 없음)", noIndex);
            print("② DB 합산 (인덱스 있음)", withIndex);
            print("③ 캐시 조회 (Redis)", cache);

            // 세 방법이 같은 데이터를 읽었어야 비교가 성립함
            assertThat(withIndex.lastValue()).isEqualTo(noIndex.lastValue());
            assertThat(cache.lastValue()).isEqualTo(noIndex.lastValue());
        } finally {
            cleanUp(cacheKey, indexCreated);
        }
    }

    /**
     * 넘겨받은 조회를 예열 후 반복 실행해 평균과 p95(마이크로초)를 잽니다.
     * 예열 구간은 JIT 컴파일, DB 버퍼 적재, 커넥션 준비로 느리게 나오므로 측정에서 제외합니다.
     *
     * @param lookup 측정할 조회
     * @return 평균, p95, 마지막으로 읽은 값
     */
    private Result measure(Supplier<Object> lookup) {
        for (int i = 0; i < WARM_UP; i++) {
            lookup.get();
        }

        long[] nanos = new long[ITERATIONS];
        Object last = null;
        for (int i = 0; i < ITERATIONS; i++) {
            long start = System.nanoTime();
            last = lookup.get();
            nanos[i] = System.nanoTime() - start;
        }

        Arrays.sort(nanos);
        double avgMicros = Arrays.stream(nanos).average().orElseThrow() / 1_000.0;
        double p95Micros = nanos[(int) (ITERATIONS * 0.95) - 1] / 1_000.0;
        return new Result(avgMicros, p95Micros, last);
    }

    /**
     * 계좌 10만 건을 여러 행을 한 번에 넣는 INSERT로 저장합니다.
     * JPA saveAll로 10만 건을 넣으면 오래 걸려 JdbcTemplate을 사용합니다.
     */
    private void insertAccounts() {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        int total = USER_COUNT * ACCOUNTS_PER_USER;

        for (int from = 0; from < total; from += INSERT_CHUNK_SIZE) {
            int to = Math.min(from + INSERT_CHUNK_SIZE, total);
            StringBuilder sql = new StringBuilder(
                    "INSERT INTO account (account_no, password, account_name, balance, account_type, account_state, user_id, created_at, updated_at) VALUES ");
            List<Object> params = new ArrayList<>();

            for (int i = from; i < to; i++) {
                if (i > from) {
                    sql.append(',');
                }
                sql.append("(?, ?, ?, ?, ?, ?, ?, ?, ?)");
                params.add(String.format("9%012d", i)); // 다른 테스트 계좌번호와 겹치지 않는 13자리
                params.add("encoded-password");
                params.add("성능 측정 계좌");
                params.add(BigDecimal.valueOf(10_000L * (i % 100 + 1)));
                params.add("DEPOSIT");
                params.add("ACTIVE");
                params.add(USER_ID_BASE + i / ACCOUNTS_PER_USER);
                params.add(now);
                params.add(now);
            }
            jdbcTemplate.update(sql.toString(), params.toArray());
        }
    }

    /**
     * 측정을 위해 추가한 인덱스, 계좌, 캐시를 지워 다른 테스트에 영향을 주지 않게 합니다.
     */
    private void cleanUp(String cacheKey, boolean indexCreated) {
        if (indexCreated) {
            jdbcTemplate.execute("DROP INDEX " + INDEX_NAME + " ON account");
        }
        jdbcTemplate.update("DELETE FROM account WHERE user_id BETWEEN ? AND ?",
                USER_ID_BASE, USER_ID_BASE + USER_COUNT - 1);
        redisTemplate.delete(cacheKey);
    }

    private void print(String label, Result result) {
        System.out.printf("[성능 측정] %s: 평균 %,.1f µs / p95 %,.1f µs%n", label, result.avgMicros(), result.p95Micros());
    }

    private record Result(double avgMicros, double p95Micros, Object lastValue) {
    }
}
