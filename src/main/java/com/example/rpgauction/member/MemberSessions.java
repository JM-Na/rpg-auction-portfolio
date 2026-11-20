package com.example.rpgauction.member;

import java.time.Duration;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.server.context.WebSessionServerSecurityContextRepository;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebSession;
import org.springframework.web.server.session.WebSessionIdResolver;
import reactor.core.publisher.Mono;

/** 인증 컨텍스트는 Spring Security가 복원한다. 로그인 성공 시에만 익명 세션을 인증 세션으로 바꾼다. */
class MemberSessions extends WebSessionServerSecurityContextRepository {
    private static final String CONTEXT = DEFAULT_SPRING_SECURITY_CONTEXT_ATTR_NAME;
    private static final String PROMOTING = MemberSessions.class.getName() + ".PROMOTING";
    private final WebSessionIdResolver resolver;

    MemberSessions(WebSessionIdResolver resolver) {
        this.resolver = resolver;
    }

    static boolean hasAuthenticationState(WebSession session) {
        return session.getAttribute(PROMOTING) != null || session.getAttribute(CONTEXT) != null;
    }

    @Override
    public Mono<SecurityContext> load(ServerWebExchange exchange) {
        // ID 교체 전에 들어온 요청도 인증을 복원할 때 제시한 쿠키가 현재 ID인지 확인한다.
        return exchange.getSession()
                .flatMap(session -> super.load(exchange)
                        .filter(context -> resolver.resolveSessionIds(exchange).contains(session.getId())));
    }

    Mono<Boolean> authenticate(ServerWebExchange exchange, WebSession session, Authentication authentication) {
        return Mono.defer(() -> {
            synchronized (session) {
                if (session.isExpired() || !resolver.resolveSessionIds(exchange).contains(session.getId())
                        || session.getAttribute(CONTEXT) != null
                        || session.getAttributes().putIfAbsent(PROMOTING, Boolean.TRUE) != null) {
                    return Mono.just(false);
                }
            }
            // 이전 쿠키로 Principal을 읽을 수 없도록 ID 교체를 완료한 뒤 인증 컨텍스트를 공개한다.
            return session.changeSessionId().then(Mono.fromRunnable(() -> {
                        session.getAttributes().remove(SignupSecurity.CSRF_ATTRIBUTE);
                        session.setMaxIdleTime(Duration.ofMinutes(30));
                        session.getAttributes().put(CONTEXT, new SecurityContextImpl(authentication));
                        exchange.getAttributes().put(SignupSecurity.ISSUE_SESSION_COOKIE, true);
                    }))
                    .thenReturn(true)
                    .onErrorResume(error -> session.invalidate().then(Mono.error(error)))
                    .doFinally(signal -> session.getAttributes().remove(PROMOTING));
        });
    }
}
