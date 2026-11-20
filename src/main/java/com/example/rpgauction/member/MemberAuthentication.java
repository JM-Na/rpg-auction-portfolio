package com.example.rpgauction.member;

import java.time.Duration;
import java.util.List;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticatedPrincipal;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/** 로그인 ID로 자격 증명을 조회하고, 가입과 같은 제한된 워커에서 비밀번호를 검증한다. */
@Service
class MemberAuthentication implements ReactiveAuthenticationManager {
    // 없는 계정에도 실제 자격 증명과 같은 Argon2id 비용을 적용한다. 이 값으로 회원을 인증할 수 없다.
    private static final String DUMMY_HASH = "$argon2id$v=19$m=19456,t=2,p=1$AAAAAAAAAAAAAAAAAAAAAA"
            + "$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(5);
    private final DatabaseClient db;
    private final SignupPasswordHasher hasher;

    MemberAuthentication(DatabaseClient db, SignupPasswordHasher hasher) {
        this.db = db;
        this.hasher = hasher;
    }

    @Override
    public Mono<Authentication> authenticate(Authentication request) {
        String loginId = request.getName();
        String password = (String) request.getCredentials();
        return db.sql("""
                SELECT m.id, m.display_name, c.password_hash
                FROM member_credentials c JOIN members m ON m.id = c.member_id
                WHERE c.login_id = :loginId
                """).bind("loginId", loginId).map((row, metadata) -> new Credential(
                        new Member(row.get("id", Long.class), row.get("display_name", String.class)),
                        row.get("password_hash", String.class))).one()
                .defaultIfEmpty(new Credential(null, DUMMY_HASH))
                .flatMap(credential -> hasher.matches(password, credential.hash())
                        .filter(matches -> matches && credential.member() != null)
                        .<Authentication>map(matches -> UsernamePasswordAuthenticationToken.authenticated(
                                credential.member(), null, List.of())))
                .timeout(VERIFY_TIMEOUT, Mono.error(new Unavailable()))
                .onErrorMap(error -> error instanceof SignupPasswordHasher.Busy
                                || error instanceof TransientDataAccessException
                                || error instanceof DataAccessResourceFailureException,
                        error -> new Unavailable());
    }

    record Member(long id, String displayName) implements AuthenticatedPrincipal {
        @Override
        public String getName() {
            return Long.toString(id);
        }
    }

    private record Credential(Member member, String hash) {
    }

    static final class Unavailable extends RuntimeException {
    }
}
