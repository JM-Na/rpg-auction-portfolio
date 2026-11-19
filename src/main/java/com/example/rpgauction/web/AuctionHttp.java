package com.example.rpgauction.web;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

/** 경매 등록과 입찰에서 공유하는 HTTP 입력 해석 및 오류 응답 규칙이다. */
public final class AuctionHttp {

    /** 정적 HTTP 규칙만 제공하는 클래스의 인스턴스 생성을 제한한다. */
    private AuctionHttp() {
    }

    /** 서버 principal에서 회원 ID를 읽고, 인증 정보가 없거나 ID가 유효하지 않으면 Mono.empty()를 반환한다. */
    public static Mono<Long> authenticatedMemberId(ServerWebExchange exchange) {
        // 인증 계층이 principal 이름에 내부 회원 ID를 넣는다.
        return exchange.getPrincipal().flatMap(principal -> Mono.justOrEmpty(positiveId(principal.getName())));
    }

    /** 문자열을 양의 BIGINT로 해석할 수 있으면 그 값을 반환한다. */
    public static Long positiveId(String text) {
        try {
            long id = Long.parseLong(text);
            return id > 0 ? id : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /** 표준 UUID 문자열을 읽고 파싱 또는 형식 검증에 실패하면 null을 반환한다. */
    public static UUID readUuid(JsonNode node) {
        if (!node.isString()) {
            return null;
        }
        String text = node.stringValue();
        try {
            UUID id = UUID.fromString(text);
            // fromString이 보정할 수 있는 축약 입력도 표준 UUID 문자열 형태로 다시 비교한다.
            return id.toString().equalsIgnoreCase(text) ? id : null;
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    /** 입력 필드 이름과 기계 판독용 오류 코드를 함께 전달한다. */
    public static Map<String, String> fieldError(String field, String code) {
        return Map.of("field", field, "code", code);
    }

    /** 상태와 사유 코드를 공통 Problem Details 및 필요한 재시도 헤더로 변환한다. */
    public static ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String detail,
            UUID requestId, List<Map<String, String>> errors) {
        // 등록과 입찰 계약에서 자동 재요청을 안내하는 응답은 503이다. 필드 오류 목록은 입력 오류인 400에만 붙인다.
        boolean retryable = status == HttpStatus.SERVICE_UNAVAILABLE;
        var body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        body.setProperty("retryable", retryable);
        if (requestId != null) {
            body.setProperty("requestId", requestId);
        }
        if (status == HttpStatus.BAD_REQUEST) {
            body.setProperty("errors", errors);
        }
        var response = ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (retryable) {
            response.header(HttpHeaders.RETRY_AFTER, "1");
        }
        return response.body(body);
    }
}
