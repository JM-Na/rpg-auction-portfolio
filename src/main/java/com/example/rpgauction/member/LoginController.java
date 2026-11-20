package com.example.rpgauction.member;

import static com.example.rpgauction.member.SignupProblem.*;
import static com.example.rpgauction.web.AuctionHttp.fieldError;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.CacheControl;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebSession;
import reactor.core.publisher.Mono;

/** 보안 필터의 CSRF 검사 뒤 인증 상태, 입력, 시도 한도를 확인하고 자격 증명을 검증한다. */
@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
class LoginController {
    private final MemberSessions sessions;
    private final LoginAttempts attempts;
    private final MemberAuthentication authentication;

    LoginController(MemberSessions sessions, LoginAttempts attempts, MemberAuthentication authentication) {
        this.sessions = sessions;
        this.attempts = attempts;
        this.authentication = authentication;
    }

    @PostMapping("/auth/login")
    Mono<ResponseEntity<?>> login(ServerWebExchange exchange) {
        return sessions.load(exchange).hasElement()
                .flatMap(authenticated -> authenticated
                        ? Mono.just(AUTH_ALREADY_AUTHENTICATED.response())
                        : readInput(exchange))
                .onErrorResume(error -> Mono.just(AUTH_LOGIN_FAILED.response()));
    }

    private Mono<ResponseEntity<?>> readInput(ServerWebExchange exchange) {
        try {
            if (!SignupController.validContentType(exchange.getRequest().getHeaders().getContentType())) {
                return Mono.just(AUTH_UNSUPPORTED_MEDIA_TYPE.response());
            }
        } catch (InvalidMediaTypeException error) {
            return Mono.just(AUTH_UNSUPPORTED_MEDIA_TYPE.response());
        }

        return SignupController.readBody(exchange).map(LoginController::parse)
                .defaultIfEmpty(Input.malformed())
                .flatMap(input -> submit(exchange, input))
                .onErrorResume(DataBufferLimitException.class,
                        error -> Mono.just(AUTH_REQUEST_TOO_LARGE.response()));
    }

    private Mono<ResponseEntity<?>> submit(ServerWebExchange exchange, Input input) {
        if (!input.errors().isEmpty()) {
            return Mono.just(AUTH_INVALID_REQUEST.response(input.errors()));
        }

        // 주소는 WebFlux가 제공하는 연결 정보에서 읽는다. 임의의 전달 헤더를 직접 해석하지 않는다.
        var remote = exchange.getRequest().getRemoteAddress();
        String source = remote == null || remote.getAddress() == null ? "unknown" : remote.getAddress().getHostAddress();
        var decision = attempts.admit(input.loginId(), source);
        if (decision == LoginAttempts.Decision.LIMITED) {
            return Mono.just(AUTH_RATE_LIMITED.response());
        }
        if (decision == LoginAttempts.Decision.BUSY) {
            return Mono.just(AUTH_TEMPORARILY_UNAVAILABLE.response());
        }

        var credentials = UsernamePasswordAuthenticationToken.unauthenticated(input.loginId(), input.password());
        return authentication.authenticate(credentials)
                .flatMap(verified -> exchange.getSession().flatMap(session -> success(exchange, session, verified)))
                .defaultIfEmpty(AUTH_INVALID_CREDENTIALS.response())
                .onErrorResume(MemberAuthentication.Unavailable.class,
                        error -> Mono.just(AUTH_TEMPORARILY_UNAVAILABLE.response()));
    }

    private Mono<ResponseEntity<?>> success(ServerWebExchange exchange, WebSession session, Authentication verified) {
        var member = (MemberAuthentication.Member) verified.getPrincipal();
        return sessions.authenticate(exchange, session, verified)
                .map(authenticated -> authenticated
                        ? ResponseEntity.ok().cacheControl(CacheControl.noStore())
                                .body(new LoginResponse(member.getName(), member.displayName()))
                        : AUTH_ALREADY_AUTHENTICATED.response());
    }

    /** 보호 경로의 인증·CSRF 확인이 끝나면 WebSession을 폐기한다. 세션 관리자가 쿠키를 만료시킨다. */
    @PostMapping("/auth/logout")
    Mono<ResponseEntity<?>> logout(ServerWebExchange exchange) {
        return exchange.getSession().flatMap(WebSession::invalidate)
                .then(Mono.<ResponseEntity<?>>fromSupplier(() -> {
                    exchange.getAttributes().put(SignupSecurity.EXPIRE_SESSION_COOKIE, true);
                    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
                }))
                .onErrorResume(error -> Mono.just(AUTH_LOGOUT_FAILED.response()));
    }

    private static Input parse(byte[] bytes) {
        var root = SignupController.readObject(bytes);
        if (root == null) {
            return Input.malformed();
        }
        var errors = new ArrayList<Map<String, String>>();
        var loginId = SignupController.validate(root, "loginId", 4, 32, errors).toLowerCase(Locale.ROOT);
        var password = SignupController.validate(root, "password", 15, 128, errors);
        root.propertyNames().stream().filter(name -> !name.equals("loginId") && !name.equals("password"))
                .forEach(name -> errors.add(fieldError(name, "UNKNOWN_FIELD")));
        return new Input(loginId, password, errors);
    }

    private record Input(String loginId, String password, List<Map<String, String>> errors) {
        static Input malformed() {
            return new Input("", "", List.of(Map.of("code", "MALFORMED_JSON")));
        }
    }

    private record LoginResponse(String memberId, String displayName) {
    }
}
