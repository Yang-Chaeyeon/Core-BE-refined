package org.creditto.core_banking.domain.account.event;

/**
 * 사용자의 총 잔액(계좌 수 · 잔액 합계)이 바뀌었음을 알리는 이벤트입니다.
 * 계좌 생성, 입금 · 출금, 해외송금처럼 총 잔액 조회 결과가 달라지는 작업에서 발행합니다.
 *
 * @param userId 총 잔액이 바뀐 사용자 ID
 */
public record TotalBalanceChangedEvent(Long userId) {
}
