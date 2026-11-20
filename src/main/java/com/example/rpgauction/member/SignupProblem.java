package com.example.rpgauction.member;

import java.util.List;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * 가입 단계에서 필터와 컨트롤러가 사용하는 오류 계약이다.
 * 일시 실패에만 재시도 헤더를 붙이고, 저장 결과를 확인할 수 없는 503은 자동 재시도 대상으로 표시하지 않는다.
 */
enum SignupProblem {
    MEMBER_INVALID_REQUEST(HttpStatus.BAD_REQUEST, "가입 입력을 확인해 주세요."),
    AUTH_CSRF_INVALID(HttpStatus.FORBIDDEN, "CSRF 토큰을 확인해 주세요."),
    MEMBER_LOGIN_ID_TAKEN(HttpStatus.CONFLICT, "이미 사용 중인 로그인 ID입니다."),
    MEMBER_REQUEST_TOO_LARGE(HttpStatus.valueOf(413), "가입 요청 본문이 너무 큽니다."),
    MEMBER_UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UTF-8 JSON 본문을 보내 주세요."),
    AUTH_CSRF_SESSION_CAPACITY("새 가입 세션을 시작할 수 없습니다.", 5),
    MEMBER_SIGNUP_BUSY("가입 요청이 많습니다. 잠시 뒤 다시 시도해 주세요.", 1),
    MEMBER_SIGNUP_TEMPORARILY_UNAVAILABLE("가입이 완료되지 않았습니다. 잠시 뒤 다시 시도해 주세요.", 1),
    MEMBER_SIGNUP_OUTCOME_UNKNOWN(HttpStatus.SERVICE_UNAVAILABLE, "가입이 완료됐는지 확인할 수 없습니다."),
    MEMBER_SIGNUP_FAILED(HttpStatus.INTERNAL_SERVER_ERROR, "가입을 처리할 수 없습니다."),
    AUTH_INVALID_REQUEST(HttpStatus.BAD_REQUEST, "로그인 입력을 확인해 주세요."),
    AUTH_INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "로그인 ID 또는 비밀번호를 확인해 주세요."),
    AUTH_REQUIRED(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다."),
    AUTH_ALREADY_AUTHENTICATED(HttpStatus.CONFLICT, "이미 로그인되어 있습니다."),
    AUTH_REQUEST_TOO_LARGE(HttpStatus.valueOf(413), "로그인 요청 본문이 너무 큽니다."),
    AUTH_UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UTF-8 JSON 본문을 보내 주세요."),
    AUTH_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "잠시 뒤 다시 시도해 주세요.", 60),
    AUTH_TEMPORARILY_UNAVAILABLE("현재 로그인을 처리할 수 없습니다. 잠시 뒤 다시 시도해 주세요.", 1),
    AUTH_LOGIN_FAILED(HttpStatus.INTERNAL_SERVER_ERROR, "로그인 처리 결과를 확인할 수 없습니다."),
    AUTH_LOGOUT_FAILED(HttpStatus.INTERNAL_SERVER_ERROR, "로그아웃 처리 결과를 확인할 수 없습니다.");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpStatus status;
    private final String detail;
    private final int retryAfter;

    SignupProblem(HttpStatus status, String detail) {
        this(status, detail, 0);
    }

    SignupProblem(String detail, int retryAfter) {
        this(HttpStatus.SERVICE_UNAVAILABLE, detail, retryAfter);
    }

    SignupProblem(HttpStatus status, String detail, int retryAfter) {
        this.status = status;
        this.detail = detail;
        this.retryAfter = retryAfter;
    }

    ResponseEntity<ProblemDetail> response() {
        return response(List.of());
    }

    /** 컨트롤러 응답을 구성한다. 입력 오류를 수정해야 하는 400에 필드별 오류를 제공한다. */
    ResponseEntity<ProblemDetail> response(List<Map<String, String>> errors) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", name());
        problem.setProperty("retryable", retryAfter > 0);
        if (status == HttpStatus.BAD_REQUEST) {
            problem.setProperty("errors", errors);
        }
        var response = ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .cacheControl(CacheControl.noStore());
        if (retryAfter > 0) {
            response.header(HttpHeaders.RETRY_AFTER, Integer.toString(retryAfter));
        }
        return response.body(problem);
    }

    /** CSRF 실패는 컨트롤러에 도달하지 않으므로 보안 필터에서 직접 응답을 쓴다. */
    Mono<Void> write(ServerWebExchange exchange) {
        var response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        response.getHeaders().setCacheControl(CacheControl.noStore());
        byte[] body = JSON.writeValueAsBytes(Map.of("title", status.getReasonPhrase(), "status", status.value(),
                "detail", detail, "code", name(), "retryable", false));
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }
}
