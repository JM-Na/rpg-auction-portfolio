package com.example.rpgauction;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.ReactiveUserDetailsServiceAutoConfiguration;

/**
 * RPG 경매 애플리케이션의 시작점이다. Flyway가 PostgreSQL 스키마를 준비하고,
 * HTTP 요청의 데이터 접근은 WebFlux와 R2DBC로 수행한다.
 * 로그인은 저장된 회원 자격 증명을 검증하며 Boot의 기본 사용자와 임시 비밀번호를 생성하지 않는다.
 *
 * <ul>
 *   <li>회원 가입은 <code>SignupSecurity → SignupController → SignupService → SignupStore</code>를 거친다.
 *       CSRF와 입력을 검증한 뒤 자격 증명, 회원, 지갑, 지급한 Gold를 한 트랜잭션으로 기록한다.</li>
 *   <li>로그인은 <code>LoginController → MemberAuthentication → MemberSessions</code>를 거친다.
 *       검증에 성공하면 인증 세션을 만들고 이후 요청에서 회원 ID를 Principal로 복원한다.</li>
 *   <li>경매 조회는 <code>AuctionQueryController → AuctionQueryStore</code>에서 목록과 상세를 구성한다.
 *       등록·취소·입찰은 각 컨트롤러가 서버 Principal의 회원 ID를 읽어 쓰기 서비스에 넘긴다.</li>
 *   <li>경매 정산은 <code>AuctionSettlementScheduler → AuctionSettlementBatch → AuctionSettlementService</code>에서
 *       시작한다. 배치가 후보를 찾고 서비스가 후보마다 별도 트랜잭션으로 정산한다.</li>
 * </ul>
 */
@SpringBootApplication(exclude = ReactiveUserDetailsServiceAutoConfiguration.class)
public class RpgAuctionApplication {

    /** Spring Boot를 시작하고 실행 인자를 전달한다. */
    public static void main(String[] args) {
        SpringApplication.run(RpgAuctionApplication.class, args);
    }
}
