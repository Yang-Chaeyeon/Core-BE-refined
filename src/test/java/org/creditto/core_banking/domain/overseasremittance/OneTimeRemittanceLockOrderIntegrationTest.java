package org.creditto.core_banking.domain.overseasremittance;

import org.creditto.core_banking.domain.account.entity.Account;
import org.creditto.core_banking.domain.account.entity.AccountState;
import org.creditto.core_banking.domain.account.entity.AccountType;
import org.creditto.core_banking.domain.account.repository.AccountRepository;
import org.creditto.core_banking.domain.account.service.AccountLockService;
import org.creditto.core_banking.domain.exchange.dto.ExchangeRateRes;
import org.creditto.core_banking.domain.overseasremittance.dto.OverseasRemittanceRequestDto;
import org.creditto.core_banking.domain.overseasremittance.service.OneTimeRemittanceService;
import org.creditto.core_banking.domain.remittancefee.entity.FlatServiceFee;
import org.creditto.core_banking.domain.remittancefee.entity.NetworkFee;
import org.creditto.core_banking.domain.remittancefee.entity.PctServiceFee;
import org.creditto.core_banking.domain.remittancefee.repository.FlatServiceFeeRepository;
import org.creditto.core_banking.domain.remittancefee.repository.NetworkFeeRepository;
import org.creditto.core_banking.domain.remittancefee.repository.PctServiceFeeRepository;
import org.creditto.core_banking.domain.transaction.repository.TransactionRepository;
import org.creditto.core_banking.global.common.CurrencyCode;
import org.creditto.core_banking.global.feign.ExchangeRateProvider;
import org.creditto.core_banking.support.IntegrationTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;

/**
 * 일회성 해외송금에서 계좌 락이 풀리는 시점에 송금 결과가 이미 커밋되어 있는지 확인합니다.
 *
 * <p>계좌 락은 같은 계좌의 요청을 한 줄로 세워, 다음 요청이 앞 요청의 커밋된 결과를 보게 하는 장치입니다.
 * 락이 커밋보다 먼저 풀리면, 다음 요청은 락을 얻은 순간에도 앞 요청의 출금을 볼 수 없습니다.</p>
 *
 * <p>락이 풀린 직후 별도 트랜잭션(별도 커넥션)으로 거래내역을 조회해, 다음 요청이 보게 될 상태를 그대로 확인합니다.</p>
 */
@DisplayName("[통합] 일회성 해외송금 계좌 락 해제와 커밋 순서")
class OneTimeRemittanceLockOrderIntegrationTest extends IntegrationTestSupport {

    private static final String PASSWORD = "1234";
    private static final BigDecimal INITIAL_BALANCE = new BigDecimal("1000000");
    private static final BigDecimal SEND_AMOUNT_USD = new BigDecimal("100");
    private static final Map<String, ExchangeRateRes> RATES = Map.of(
            "USD", ExchangeRateRes.builder()
                    .currencyUnit("USD")
                    .baseRate("1,400.00")
                    .currencyName("미국 달러")
                    .build()
    );

    @MockitoBean
    private ExchangeRateProvider exchangeRateProvider;

    @MockitoSpyBean
    private AccountLockService accountLockService;

    @Autowired
    private OneTimeRemittanceService oneTimeRemittanceService;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private FlatServiceFeeRepository flatServiceFeeRepository;

    @Autowired
    private PctServiceFeeRepository pctServiceFeeRepository;

    @Autowired
    private NetworkFeeRepository networkFeeRepository;

    private Account account;

    @BeforeEach
    void setUp() {
        // 수수료 정책은 테스트 간에 공유되므로 없을 때만 저장 (고정 수수료가 있어 송금 1건당 수수료 · 출금 거래내역 2건이 생김)
        if (flatServiceFeeRepository.count() == 0) {
            flatServiceFeeRepository.save(FlatServiceFee.of(null, new BigDecimal("999999999999"), new BigDecimal("5000")));
        }
        if (pctServiceFeeRepository.count() == 0) {
            pctServiceFeeRepository.save(PctServiceFee.of(null, BigDecimal.ZERO, false));
        }
        if (networkFeeRepository.findByCurrencyCode(CurrencyCode.USD).isEmpty()) {
            networkFeeRepository.save(NetworkFee.of(null, CurrencyCode.USD, BigDecimal.ONE));
        }

        account = accountRepository.save(Account.of(
                null, passwordEncoder.encode(PASSWORD), "락 순서 테스트 계좌",
                INITIAL_BALANCE, AccountType.DEPOSIT, AccountState.ACTIVE, 1L
        ));

        given(exchangeRateProvider.getExchangeRates()).willReturn(RATES);
    }

    @Test
    @DisplayName("계좌 락이 풀린 시점에는 송금 거래내역이 이미 커밋되어 다른 트랜잭션에서 보인다")
    void accountLockIsReleasedAfterCommit() {
        // given: 계좌 락 실행(락 획득 → 송금 → 락 해제)이 끝난 직후, 별도 트랜잭션에서 보이는 거래내역 수를 기록
        AtomicInteger visibleAfterUnlock = new AtomicInteger(-1);
        willAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            visibleAfterUnlock.set(countTransactionsInNewTransaction(account.getId()));
            return result;
        }).given(accountLockService).executeWithLock(anyLong(), any(AccountLockService.LockCallback.class));

        // when
        oneTimeRemittanceService.processRemittance(account.getUserId(), request());

        // then: 수수료 · 출금 거래내역 2건이 락 해제 시점에 이미 커밋되어 있어야 함
        assertThat(visibleAfterUnlock.get()).isEqualTo(2);
    }

    /**
     * 현재 스레드의 트랜잭션과 분리된 새 트랜잭션(새 커넥션)으로 계좌의 거래내역 수를 조회합니다.
     * 커밋되지 않은 거래내역은 이 조회에서 보이지 않으므로, 다른 요청이 보게 될 상태와 같습니다.
     *
     * @param accountId 조회할 계좌 ID
     * @return 커밋되어 다른 트랜잭션에서 보이는 거래내역 수
     */
    private int countTransactionsInNewTransaction(Long accountId) {
        TransactionTemplate newTransaction = new TransactionTemplate(transactionManager);
        newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Integer count = newTransaction.execute(status -> transactionRepository.findByAccountId(accountId).size());
        return count == null ? 0 : count;
    }

    private OverseasRemittanceRequestDto request() {
        return OverseasRemittanceRequestDto.builder()
                .accountNo(account.getAccountNo())
                .password(PASSWORD)
                .recipientInfo(OverseasRemittanceRequestDto.RecipientInfo.builder()
                        .name("John Doe")
                        .accountNo(UUID.randomUUID().toString().substring(0, 12))
                        .bankName("Test Bank")
                        .bankCode("CHASUS33XXX")
                        .phoneCc("+1")
                        .phoneNo("310-555-1234")
                        .country("USA")
                        .receiveCurrency(CurrencyCode.USD)
                        .build())
                .recurId(null)
                .startDate(LocalDate.now())
                .sendCurrency(CurrencyCode.KRW)
                .targetAmount(SEND_AMOUNT_USD)
                .build();
    }
}
