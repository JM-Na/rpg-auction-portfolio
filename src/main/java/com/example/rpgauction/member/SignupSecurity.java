package com.example.rpgauction.member;

import static org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers.pathMatchers;

import java.time.Duration;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.security.web.server.csrf.ServerCsrfTokenRequestHandler;
import org.springframework.security.web.server.csrf.WebSessionServerCsrfTokenRepository;
import org.springframework.security.web.server.csrf.XorServerCsrfTokenRequestAttributeHandler;
import org.springframework.security.web.server.util.matcher.OrServerWebExchangeMatcher;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.session.DefaultWebSessionManager;
import org.springframework.web.server.session.InMemoryWebSessionStore;
import org.springframework.web.server.session.WebSessionIdResolver;
import reactor.core.publisher.Mono;

/**
 * 가입에 필요한 익명 CSRF 세션과 두 HTTP 진입점의 보안 필터를 구성한다.
 * 회원 가입 단계에서는 경매 경로가 기존 처리 흐름을 사용하도록 이 체인의 적용 범위를 분리한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@EnableWebFluxSecurity
class SignupSecurity {

    /** 토큰 조회는 익명으로 허용하고, 가입 POST의 CSRF 검사는 본문을 읽는 컨트롤러보다 먼저 수행한다. */
    @Bean
    SecurityWebFilterChain signupSecurityChain(ServerHttpSecurity http, InMemoryWebSessionStore signupSessionStore) {
        return http.securityMatcher(new OrServerWebExchangeMatcher(
                        pathMatchers(HttpMethod.GET, "/auth/csrf"), pathMatchers(HttpMethod.POST, "/members")))
                .authorizeExchange(rules -> rules.anyExchange().permitAll())
                .csrf(csrf -> csrf.csrfTokenRepository(new SignupCsrfRepository(signupSessionStore))
                        .csrfTokenRequestHandler(new HeaderCsrfHandler())
                        .accessDeniedHandler((exchange, denied) -> SignupProblem.AUTH_CSRF_INVALID.write(exchange)))
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .requestCache(ServerHttpSecurity.RequestCacheSpec::disable)
                .build();
    }

    /** 토큰 발급 요청이 사용할 수 있는 익명 세션 수와 유휴 시간을 제한한다. */
    @Bean
    InMemoryWebSessionStore signupSessionStore(@Value("${signup.csrf.max-sessions:1000}") int maxSessions) {
        var store = new InMemoryWebSessionStore();
        store.setMaxSessions(maxSessions);
        store.setDefaultMaxIdleTime(Duration.ofMinutes(10));
        return store;
    }

    /** 쿠키로 연결된 WebSession과 토큰 저장소가 같은 인메모리 저장소를 사용하도록 연결한다. */
    @Bean
    DefaultWebSessionManager webSessionManager(InMemoryWebSessionStore signupSessionStore,
            WebSessionIdResolver sessionIdResolver) {
        var manager = new DefaultWebSessionManager();
        manager.setSessionStore(signupSessionStore);
        manager.setSessionIdResolver(sessionIdResolver);
        return manager;
    }

    private static final class SignupCsrfRepository extends WebSessionServerCsrfTokenRepository {
        private static final String ATTRIBUTE = WebSessionServerCsrfTokenRepository.class.getName() + ".CSRF_TOKEN";
        private final InMemoryWebSessionStore store;

        SignupCsrfRepository(InMemoryWebSessionStore store) {
            this.store = store;
            setSessionAttributeName(ATTRIBUTE);
        }

        @Override
        public Mono<Void> saveToken(ServerWebExchange exchange, CsrfToken token) {
            // 토큰 조회에서만 익명 세션을 할당한다. CSRF에 실패한 POST는 세션을 만들지 않는다.
            if (exchange.getRequest().getMethod() != HttpMethod.GET) {
                return Mono.empty();
            }
            return exchange.getSession().flatMap(session -> {
                // 여러 GET이 동시에 새 세션을 만들 때도 용량 확인과 저장은 한 요청씩 수행한다.
                synchronized (store) {
                    var sessions = store.getSessions();
                    if (!sessions.containsKey(session.getId()) && sessions.size() >= store.getMaxSessions()) {
                        store.removeExpiredSessions();
                        if (sessions.size() >= store.getMaxSessions()) {
                            return Mono.error(new SessionCapacity());
                        }
                    }
                    // 익명 상태에서는 세션 ID를 교체할 필요가 없다. 로그인 시의 ID 교체는 후속 작업에서 처리한다.
                    session.getAttributes().put(ATTRIBUTE, token);
                    return session.save();
                }
            });
        }
    }

    /** Spring Security의 XOR 처리를 유지하며 가입 POST의 CSRF 값은 헤더에서만 받는다. */
    private static final class HeaderCsrfHandler implements ServerCsrfTokenRequestHandler {
        private final XorServerCsrfTokenRequestAttributeHandler delegate =
                new XorServerCsrfTokenRequestAttributeHandler();

        @Override
        public void handle(ServerWebExchange exchange, Mono<CsrfToken> token) {
            delegate.handle(exchange, token);
        }

        @Override
        public Mono<String> resolveCsrfTokenValue(ServerWebExchange exchange, CsrfToken token) {
            // 헤더가 없으면 폼 본문에서 토큰을 찾지 않고 즉시 검증 실패로 처리한다.
            return exchange.getRequest().getHeaders().getFirst(token.getHeaderName()) == null
                    ? Mono.empty() : delegate.resolveCsrfTokenValue(exchange, token);
        }
    }

    static final class SessionCapacity extends RuntimeException {
    }
}
