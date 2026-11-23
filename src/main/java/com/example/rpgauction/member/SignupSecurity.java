package com.example.rpgauction.member;

import static org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers.pathMatchers;

import java.time.Duration;
import java.util.List;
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
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.session.DefaultWebSessionManager;
import org.springframework.web.server.session.InMemoryWebSessionStore;
import org.springframework.web.server.session.WebSessionIdResolver;
import reactor.core.publisher.Mono;

/**
 * 공개 읽기와 인증 진입점을 허용하고, 경매 쓰기와 로그아웃에는 인증과 CSRF를 요구한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@EnableWebFluxSecurity
class SignupSecurity {

    static final String CSRF_ATTRIBUTE = WebSessionServerCsrfTokenRepository.class.getName() + ".CSRF_TOKEN";
    static final String ISSUE_SESSION_COOKIE = SignupSecurity.class.getName() + ".ISSUE_SESSION_COOKIE";
    static final String EXPIRE_SESSION_COOKIE = SignupSecurity.class.getName() + ".EXPIRE_SESSION_COOKIE";

    @Bean
    MemberSessions memberSessions(WebSessionIdResolver resolver) {
        return new MemberSessions(resolver);
    }

    /** CSRF 필터에서 거절하더라도 보호 경로의 미인증 요청에는 401을 우선한다. */
    @Bean
    SecurityWebFilterChain securityChain(ServerHttpSecurity http, InMemoryWebSessionStore signupSessionStore,
            MemberSessions sessions) {
        var protectedWrites = pathMatchers(HttpMethod.POST, "/auth/logout", "/auctions",
                "/auctions/{auctionId}/bids", "/auctions/{auctionId}/cancel");
        return http.securityContextRepository(sessions)
                .authorizeExchange(rules -> rules
                        .pathMatchers(HttpMethod.GET, "/auth/csrf", "/auctions", "/auctions/{auctionId}").permitAll()
                        .pathMatchers(HttpMethod.GET, "/me/items", "/me/wallet", "/me/bids", "/me/auctions").authenticated()
                        .pathMatchers(HttpMethod.GET, "/auctions/{auctionId}/bids/{bidId}").authenticated()
                        .pathMatchers(HttpMethod.HEAD, "/auth/csrf").permitAll()
                        .pathMatchers(HttpMethod.POST, "/members", "/auth/login").permitAll()
                        .matchers(protectedWrites).authenticated()
                        .anyExchange().denyAll())
                .csrf(csrf -> csrf.csrfTokenRepository(new SignupCsrfRepository(signupSessionStore))
                        .csrfTokenRequestHandler(new HeaderCsrfHandler())
                        .accessDeniedHandler((exchange, denied) -> protectedWrites.matches(exchange)
                                .flatMap(match -> match.isMatch()
                                        ? sessions.load(exchange).hasElement().flatMap(authenticated ->
                                                (authenticated ? SignupProblem.AUTH_CSRF_INVALID
                                                        : SignupProblem.AUTH_REQUIRED).write(exchange))
                                        : SignupProblem.AUTH_CSRF_INVALID.write(exchange))))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(
                        (exchange, failure) -> SignupProblem.AUTH_REQUIRED.write(exchange)))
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
        manager.setSessionIdResolver(new WebSessionIdResolver() {
            @Override
            public List<String> resolveSessionIds(ServerWebExchange exchange) {
                return sessionIdResolver.resolveSessionIds(exchange);
            }

            @Override
            public void setSessionId(ServerWebExchange exchange, String id) {
                // 옛 쿠키로 동시에 들어온 요청의 응답에 새 인증 쿠키를 담지 않는다.
                if (Boolean.TRUE.equals(exchange.getAttribute(ISSUE_SESSION_COOKIE))) {
                    sessionIdResolver.setSessionId(exchange, id);
                }
            }

            @Override
            public void expireSession(ServerWebExchange exchange) {
                // 이전 쿠키를 가진 요청의 늦은 오류 응답이 새 로그인 쿠키를 지우지 않게 한다.
                if (Boolean.TRUE.equals(exchange.getAttribute(EXPIRE_SESSION_COOKIE))) {
                    sessionIdResolver.expireSession(exchange);
                }
            }
        });
        return manager;
    }

    private static final class SignupCsrfRepository extends WebSessionServerCsrfTokenRepository {
        private final InMemoryWebSessionStore store;

        SignupCsrfRepository(InMemoryWebSessionStore store) {
            this.store = store;
            setSessionAttributeName(CSRF_ATTRIBUTE);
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
                    boolean newSession = !sessions.containsKey(session.getId());
                    if (newSession && sessions.size() >= store.getMaxSessions()) {
                        store.removeExpiredSessions();
                        if (sessions.size() >= store.getMaxSessions()) {
                            return Mono.error(new SessionCapacity());
                        }
                    }
                    // 토큰 조회는 같은 세션을 유지한다. 세션 ID 교체는 인증이 성공했을 때만 수행한다.
                    session.getAttributes().put(CSRF_ATTRIBUTE, token);
                    if (newSession && !MemberSessions.hasAuthenticationState(session)) {
                        exchange.getAttributes().put(ISSUE_SESSION_COOKIE, true);
                    }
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
