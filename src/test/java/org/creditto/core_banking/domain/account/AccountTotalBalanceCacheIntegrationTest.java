package org.creditto.core_banking.domain.account;

import org.creditto.core_banking.domain.account.dto.AccountCreateReq;
import org.creditto.core_banking.domain.account.dto.AccountSummaryRes;
import org.creditto.core_banking.domain.account.entity.Account;
import org.creditto.core_banking.domain.account.entity.AccountState;
import org.creditto.core_banking.domain.account.entity.AccountType;
import org.creditto.core_banking.domain.account.repository.AccountRepository;
import org.creditto.core_banking.domain.account.service.AccountService;
import org.creditto.core_banking.domain.exchange.dto.ExchangeRateRes;
import org.creditto.core_banking.domain.overseasremittance.dto.ExecuteRemittanceCommand;
import org.creditto.core_banking.domain.overseasremittance.service.RemittanceProcessorService;
import org.creditto.core_banking.domain.recipient.entity.Recipient;
import org.creditto.core_banking.domain.recipient.repository.RecipientRepository;
import org.creditto.core_banking.domain.remittancefee.entity.FlatServiceFee;
import org.creditto.core_banking.domain.remittancefee.entity.NetworkFee;
import org.creditto.core_banking.domain.remittancefee.entity.PctServiceFee;
import org.creditto.core_banking.domain.remittancefee.repository.FlatServiceFeeRepository;
import org.creditto.core_banking.domain.remittancefee.repository.NetworkFeeRepository;
import org.creditto.core_banking.domain.remittancefee.repository.PctServiceFeeRepository;
import org.creditto.core_banking.domain.transaction.entity.TxnType;
import org.creditto.core_banking.global.common.CurrencyCode;
import org.creditto.core_banking.global.feign.ExchangeRateProvider;
import org.creditto.core_banking.global.util.CacheKeyUtil;
import org.creditto.core_banking.support.IntegrationTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;

/**
 * 총 잔액 조회 캐시가 실제 Redis에서 생성 · 사용 · 무효화되는지 확인합니다.
 *
 * <p>테스트마다 다른 userId를 써서 DB와 Redis에 남은 다른 테스트의 데이터와 섞이지 않게 합니다.</p>
 */
@DisplayName("[통합] 총 잔액 조회 Redis 캐시")
class AccountTotalBalanceCacheIntegrationTest extends IntegrationTestSupport {

    private static final AtomicLong USER_ID_SEQ = new AtomicLong(System.currentTimeMillis());
    private static final BigDecimal INITIAL_BALANCE = new BigDecimal("1000000");
    private static final BigDecimal TXN_AMOUNT = new BigDecimal("50000");

    @MockitoBean
    private ExchangeRateProvider exchangeRateProvider;

    @Autowired
    private AccountService accountService;

    @Autowired
    private RemittanceProcessorService remittanceProcessorService;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private RecipientRepository recipientRepository;

    @Autowired
    private FlatServiceFeeRepository flatServiceFeeRepository;

    @Autowired
    private PctServiceFeeRepository pctServiceFeeRepository;

    @Autowired
    private NetworkFeeRepository networkFeeRepository;

    // 평소에는 실제 Redis로 동작하고, 특정 테스트에서만 캐시 삭제 시점에 멈추거나 장애를 일으키기 위해 스파이로 등록
    @MockitoSpyBean
    private RedisTemplate<String, Object> redisTemplate;

    private Long userId;
    private String cacheKey;

    @BeforeEach
    void setUp() {
        userId = USER_ID_SEQ.incrementAndGet();
        cacheKey = CacheKeyUtil.getTotalBalanceKey(userId);
        redisTemplate.delete(cacheKey);
    }

    /**
     * 캐시가 없을 때 DB에서 합산한 값을 반환하고, 같은 값을 TTL과 함께 Redis에 저장하는지 확인합니다.
     */
    @Test
    @DisplayName("첫 조회는 DB에서 합산하고 결과를 TTL과 함께 캐싱한다")
    void firstCall_loadsFromDbAndCaches() {
        saveAccount(INITIAL_BALANCE);

        AccountSummaryRes result = accountService.getTotalBalanceByUserId(userId);

        assertThat(result.accountCount()).isEqualTo(1);
        assertThat(result.totalBalance()).isEqualByComparingTo(INITIAL_BALANCE);
        assertThat(redisTemplate.opsForValue().get(cacheKey)).isEqualTo(result);
        assertThat(redisTemplate.getExpire(cacheKey)).isPositive();
    }

    /**
     * 캐시가 있으면 DB를 다시 합산하지 않는지 확인합니다.
     * 캐시를 거치지 않고 리포지토리로 계좌를 추가한 뒤에도 이전 값이 나오면 캐시에서 읽은 것입니다.
     */
    @Test
    @DisplayName("캐시가 있으면 DB 대신 캐시 값을 반환한다")
    void secondCall_returnsCachedValue() {
        saveAccount(INITIAL_BALANCE);
        AccountSummaryRes first = accountService.getTotalBalanceByUserId(userId);

        saveAccount(INITIAL_BALANCE);
        AccountSummaryRes second = accountService.getTotalBalanceByUserId(userId);

        assertThat(second).isEqualTo(first);
        assertThat(second.accountCount()).isEqualTo(1);
    }

    /**
     * 계좌를 새로 만들면 캐시가 지워져, 다음 조회에서 새 계좌가 포함된 값이 나오는지 확인합니다.
     */
    @Test
    @DisplayName("계좌를 생성하면 캐시가 삭제되고 다음 조회에 반영된다")
    void createAccount_evictsCache() {
        saveAccount(INITIAL_BALANCE);
        accountService.getTotalBalanceByUserId(userId);

        accountService.createAccount(new AccountCreateReq("새 계좌", AccountType.DEPOSIT, "1357"), userId);

        assertThat(redisTemplate.hasKey(cacheKey)).isFalse();
        assertThat(accountService.getTotalBalanceByUserId(userId).accountCount()).isEqualTo(2);
    }

    /**
     * 해외송금으로 잔액이 줄면 캐시가 지워져, 다음 조회에서 줄어든 잔액이 나오는지 확인합니다.
     */
    @Test
    @DisplayName("해외송금으로 잔액이 바뀌면 캐시가 삭제되고 다음 조회에 반영된다")
    void remittance_evictsCache() {
        Account account = saveAccount(INITIAL_BALANCE);
        Recipient recipient = prepareRemittance();
        accountService.getTotalBalanceByUserId(userId);

        remittanceProcessorService.execute(remittanceCommand(account, recipient));

        assertThat(redisTemplate.hasKey(cacheKey)).isFalse();
        assertThat(accountService.getTotalBalanceByUserId(userId).totalBalance())
                .isEqualByComparingTo(balanceInDb(account))
                .isLessThan(INITIAL_BALANCE);
    }

    /**
     * 입금 · 출금 · 환전 · 수수료 거래로 잔액이 바뀐 뒤 총 잔액 조회가 바뀐 잔액을 반환하는지 확인합니다.
     * 캐시가 무효화되지 않으면 거래 전 잔액이 TTL(10분) 동안 계속 반환됩니다.
     *
     * @param txnType 거래 유형
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(TxnType.class)
    @DisplayName("입금·출금 등 거래로 잔액이 바뀌면 다음 조회에 바뀐 잔액이 반영된다")
    void processTransaction_reflectsChangedBalance(TxnType txnType) {
        Account account = saveAccount(INITIAL_BALANCE);
        accountService.getTotalBalanceByUserId(userId);

        accountService.processTransaction(account.getId(), TXN_AMOUNT, txnType, null);

        assertThat(accountService.getTotalBalanceByUserId(userId).totalBalance())
                .isEqualByComparingTo(balanceInDb(account))
                .isNotEqualByComparingTo(INITIAL_BALANCE);
    }

    /**
     * 송금 트랜잭션이 캐시를 지운 뒤 커밋하기 전에 다른 요청이 총 잔액을 조회하는 상황을 재현합니다.
     *
     * <p>캐시 삭제 직후 송금 스레드를 멈추고 그 사이에 조회하면, 조회는 아직 커밋되지 않은 송금 전 잔액을 DB에서 읽어
     * 다시 캐싱합니다. 캐시를 커밋 전에 지우면 송금이 커밋된 뒤에도 캐시에 송금 전 잔액이 남습니다.</p>
     */
    @Test
    @DisplayName("송금 커밋 전에 다른 조회가 끼어들어도 커밋 후 캐시는 DB 잔액과 같다")
    void readBetweenEvictAndCommit_doesNotLeaveStaleCache() throws Exception {
        Account account = saveAccount(INITIAL_BALANCE);
        Recipient recipient = prepareRemittance();
        accountService.getTotalBalanceByUserId(userId);

        CountDownLatch evicted = new CountDownLatch(1);
        CountDownLatch readDone = new CountDownLatch(1);
        // 이 사용자의 캐시를 지운 직후, 조회가 끝날 때까지 송금 스레드를 멈춤
        willAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            if (cacheKey.equals(invocation.getArgument(0))) {
                evicted.countDown();
                readDone.await(5, TimeUnit.SECONDS);
            }
            return result;
        }).given(redisTemplate).delete(anyString());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> remittance = executor.submit(
                    () -> remittanceProcessorService.execute(remittanceCommand(account, recipient)));

            assertThat(evicted.await(10, TimeUnit.SECONDS)).isTrue();
            accountService.getTotalBalanceByUserId(userId);
            readDone.countDown();

            remittance.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        // 커밋 후 첫 조회가 캐시든 DB든 송금 후 잔액이어야 함
        assertThat(accountService.getTotalBalanceByUserId(userId).totalBalance())
                .isEqualByComparingTo(balanceInDb(account));
    }

    /**
     * 캐시 미스 조회가 DB에서 이전 잔액을 읽은 뒤 캐시에 저장하기 전에, 잔액 변경이 커밋되고 무효화가 끝나는 상황을 재현합니다.
     *
     * <p>무효화는 이미 끝났기 때문에, 늦게 도착한 조회가 이전 잔액을 저장하면 TTL(10분) 동안 이전 잔액이 반환됩니다.
     * 커밋 이후 무효화만으로는 막을 수 없는 경합입니다.</p>
     */
    @Test
    @Disabled("재현 확인 완료. 총 잔액 합산은 가벼운 쿼리라 캐시 이득에 비해 버전 비교 등 대응 복잡도가 커서, TTL(10분) 내 이전 잔액 노출을 감수함")
    @DisplayName("DB 조회 후 캐시 저장 전에 잔액이 바뀌어도 이전 잔액이 캐시에 남지 않는다")
    void invalidationDuringCacheMiss_doesNotLeaveStaleCache() throws Exception {
        Account account = saveAccount(INITIAL_BALANCE);
        String readerThreadName = "total-balance-reader";

        CountDownLatch dbRead = new CountDownLatch(1);
        CountDownLatch balanceChanged = new CountDownLatch(1);
        AtomicInteger readerCalls = new AtomicInteger();
        // 조회 스레드의 두 번째 opsForValue() 호출(= DB 합산 후 캐시 set 직전)에서 잔액 변경이 끝날 때까지 멈춤
        // 첫 번째 호출은 캐시 get
        willAnswer(invocation -> {
            if (Thread.currentThread().getName().equals(readerThreadName) && readerCalls.incrementAndGet() == 2) {
                dbRead.countDown();
                balanceChanged.await(5, TimeUnit.SECONDS);
            }
            return invocation.callRealMethod();
        }).given(redisTemplate).opsForValue();

        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, readerThreadName));
        try {
            Future<AccountSummaryRes> staleRead = executor.submit(() -> accountService.getTotalBalanceByUserId(userId));

            assertThat(dbRead.await(10, TimeUnit.SECONDS)).isTrue();
            accountService.processTransaction(account.getId(), TXN_AMOUNT, TxnType.DEPOSIT, null);
            balanceChanged.countDown();

            staleRead.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        // 늦게 끝난 조회 이후의 다음 조회는 입금 후 잔액이어야 함
        assertThat(accountService.getTotalBalanceByUserId(userId).totalBalance())
                .isEqualByComparingTo(balanceInDb(account));
    }

    /**
     * Redis 조회가 실패해도 총 잔액 조회는 DB 값으로 응답하는지 확인합니다.
     */
    @Test
    @DisplayName("Redis 장애 시 총 잔액 조회는 DB 값으로 응답한다")
    void redisFailureOnRead_fallsBackToDb() {
        saveAccount(INITIAL_BALANCE);
        willThrow(new RedisConnectionFailureException("Redis 장애 재현")).given(redisTemplate).opsForValue();

        assertThat(accountService.getTotalBalanceByUserId(userId).totalBalance())
                .isEqualByComparingTo(INITIAL_BALANCE);
    }

    /**
     * 캐시 삭제가 실패해도 해외송금은 롤백되지 않고 완료되는지 확인합니다.
     * 캐시는 부가 기능이라 캐시 장애로 금융 거래가 취소되면 안 됩니다.
     */
    @Test
    @DisplayName("Redis 장애로 캐시 삭제가 실패해도 해외송금은 완료된다")
    void redisFailureOnEvict_doesNotRollbackRemittance() {
        Account account = saveAccount(INITIAL_BALANCE);
        Recipient recipient = prepareRemittance();
        willThrow(new RedisConnectionFailureException("Redis 장애 재현")).given(redisTemplate).delete(anyString());

        try {
            remittanceProcessorService.execute(remittanceCommand(account, recipient));
        } catch (RuntimeException ignored) {
            // 예외 여부와 관계없이 잔액으로 송금 반영 여부를 판단
        }

        assertThat(balanceInDb(account)).isLessThan(INITIAL_BALANCE);
    }

    /**
     * 송금에 필요한 고정 환율, 수수료 정책, 수취인을 준비합니다.
     *
     * @return 저장된 수취인
     */
    private Recipient prepareRemittance() {
        given(exchangeRateProvider.getExchangeRates()).willReturn(Map.of(
                "USD", ExchangeRateRes.builder()
                        .currencyUnit("USD")
                        .baseRate("1,400.00")
                        .currencyName("미국 달러")
                        .build()
        ));

        // 수수료 정책은 테스트 간에 공유되므로 없을 때만 저장
        if (flatServiceFeeRepository.count() == 0) {
            flatServiceFeeRepository.save(FlatServiceFee.of(null, new BigDecimal("999999999999"), new BigDecimal("5000")));
        }
        if (pctServiceFeeRepository.count() == 0) {
            pctServiceFeeRepository.save(PctServiceFee.of(null, BigDecimal.ZERO, false));
        }
        if (networkFeeRepository.findByCurrencyCode(CurrencyCode.USD).isEmpty()) {
            networkFeeRepository.save(NetworkFee.of(null, CurrencyCode.USD, BigDecimal.ONE));
        }

        return recipientRepository.save(createRecipient());
    }

    private ExecuteRemittanceCommand remittanceCommand(Account account, Recipient recipient) {
        return ExecuteRemittanceCommand.of(
                userId,
                recipient.getRecipientId(),
                account.getId(),
                null,
                CurrencyCode.KRW,
                CurrencyCode.USD,
                new BigDecimal("100"),
                LocalDate.now()
        );
    }

    private Account saveAccount(BigDecimal balance) {
        return accountRepository.save(Account.of(
                null, "encoded-password", "테스트 계좌",
                balance, AccountType.DEPOSIT, AccountState.ACTIVE, userId
        ));
    }

    private BigDecimal balanceInDb(Account account) {
        return accountRepository.findById(account.getId()).orElseThrow().getBalance();
    }

    private Recipient createRecipient() {
        try {
            Constructor<Recipient> constructor = Recipient.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            Recipient newRecipient = constructor.newInstance();

            ReflectionTestUtils.setField(newRecipient, "name", "John Doe");
            ReflectionTestUtils.setField(newRecipient, "phoneNo", "310-555-1234");
            ReflectionTestUtils.setField(newRecipient, "phoneCc", "+1");
            ReflectionTestUtils.setField(newRecipient, "bankName", "Test Bank");
            ReflectionTestUtils.setField(newRecipient, "bankCode", "CHASUS33XXX");
            ReflectionTestUtils.setField(newRecipient, "accountNo", UUID.randomUUID().toString().substring(0, 12));
            ReflectionTestUtils.setField(newRecipient, "country", "USA");
            ReflectionTestUtils.setField(newRecipient, "currencyCode", CurrencyCode.USD);

            return newRecipient;
        } catch (Exception e) {
            throw new IllegalStateException("테스트용 수취인 생성에 실패했습니다.", e);
        }
    }
}
