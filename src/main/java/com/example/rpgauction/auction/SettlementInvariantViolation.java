package com.example.rpgauction.auction;

/** 롤백 후 운영 로그에서 실패한 정산 단계를 식별할 수 있는 불변식 위반이다. */
final class SettlementInvariantViolation extends IllegalStateException {

    private final String stage;

    /** 정산 단계와 위반 내용을 함께 보관한다. */
    SettlementInvariantViolation(String stage, String message) {
        super(message);
        this.stage = stage;
    }

    /** 위반을 발견한 단계의 운영 로그 필드다. */
    String stage() {
        return stage;
    }
}
