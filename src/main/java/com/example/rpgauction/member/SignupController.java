package com.example.rpgauction.member;

import static com.example.rpgauction.web.AuctionHttp.authenticatedMemberId;
import static com.example.rpgauction.web.AuctionHttp.fieldError;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpMethod;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.MethodNotAllowedException;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 가입 요청의 HTTP 진입점이다. 먼저 GET으로 익명 세션에 연결된 CSRF 토큰을 받고,
 * 같은 세션의 쿠키와 토큰 헤더를 담은 POST가 보안 필터를 통과하면 본문을 검증한다.
 * 검증된 입력은 {@link SignupService}로 넘기고 커밋 결과를 가입 응답으로 바꾼다.
 */
@RestController
@RequiredArgsConstructor
class SignupController {

    private static final Logger log = LoggerFactory.getLogger(SignupController.class);
    static final int BODY_LIMIT = 8 * 1024;
    private static final Set<String> FIELDS = Set.of("loginId", "password", "displayName");
    private static final Pattern LOGIN_CHARS = Pattern.compile("[A-Za-z0-9_]*");
    private static final Pattern EDGE_ASCII_SPACE = Pattern.compile("^[\\x09-\\x0d ]+|[\\x09-\\x0d ]+$");
    private static final JsonMapper JSON = JsonMapper.builder().enable(
            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final SignupService service;

    /** 같은 요청의 서버 세션에서 CSRF 토큰과 인증된 회원 ID를 반환한다. */
    @GetMapping("/auth/csrf")
    Mono<ResponseEntity<?>> csrf(ServerWebExchange exchange) {
        // WebFlux는 GET 매핑으로 HEAD도 처리할 수 있지만 토큰 발급은 GET에만 허용한다.
        if (exchange.getRequest().getMethod() != HttpMethod.GET) {
            return Mono.error(new MethodNotAllowedException(exchange.getRequest().getMethod(), List.of(HttpMethod.GET)));
        }
        Mono<CsrfToken> token = exchange.getRequiredAttribute(CsrfToken.class.getName());
        return token.flatMap(value -> authenticatedMemberId(exchange)
                        .map(memberId -> new CsrfResponse(value.getHeaderName(), value.getToken(), memberId.toString()))
                        .defaultIfEmpty(new CsrfResponse(value.getHeaderName(), value.getToken(), null)))
                .<ResponseEntity<?>>map(body -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body))
                .onErrorResume(SignupSecurity.SessionCapacity.class,
                        error -> Mono.just(SignupProblem.AUTH_CSRF_SESSION_CAPACITY.response()));
    }

    /** CSRF 통과 후 미디어 타입, 실제 수신 바이트 수, JSON 구조, 필드 형식 순으로 확인한다. */
    @PostMapping("/members")
    Mono<ResponseEntity<?>> register(ServerWebExchange exchange) {
        try {
            if (!validContentType(exchange.getRequest().getHeaders().getContentType())) {
                return Mono.just(SignupProblem.MEMBER_UNSUPPORTED_MEDIA_TYPE.response());
            }
        } catch (InvalidMediaTypeException error) {
            return Mono.just(SignupProblem.MEMBER_UNSUPPORTED_MEDIA_TYPE.response());
        }
        return readBody(exchange).map(SignupController::parse)
                .defaultIfEmpty(Input.malformed())
                .flatMap(this::submit)
                .onErrorResume(DataBufferLimitException.class,
                        error -> Mono.just(SignupProblem.MEMBER_REQUEST_TOO_LARGE.response()));
    }

    /** Content-Length가 없어도 스트림에서 받은 실제 크기를 제한한다. */
    static Mono<byte[]> readBody(ServerWebExchange exchange) {
        return DataBufferUtils.join(exchange.getRequest().getBody(), BODY_LIMIT)
                .map(buffer -> {
                    try {
                        byte[] bytes = new byte[buffer.readableByteCount()];
                        buffer.read(bytes);
                        return bytes;
                    } finally {
                        DataBufferUtils.release(buffer);
                    }
                });
    }

    static boolean validContentType(MediaType type) {
        if (type == null || !"application".equalsIgnoreCase(type.getType())
                || !"json".equalsIgnoreCase(type.getSubtype())) {
            return false;
        }
        return type.getParameters().isEmpty()
                || (type.getParameters().size() == 1 && StandardCharsets.UTF_8.equals(type.getCharset()));
    }

    /** 입력 오류는 저장 전에 반환하고, 생성 응답에는 회원 식별자·표시 이름·가입 시각만 담는다. */
    private Mono<ResponseEntity<?>> submit(Input input) {
        if (!input.errors().isEmpty()) {
            return Mono.just(SignupProblem.MEMBER_INVALID_REQUEST.response(input.errors()));
        }
        return service.register(input.loginId(), input.password(), input.displayName())
                .<ResponseEntity<?>>map(member -> ResponseEntity.created(URI.create("/members/" + member.id()))
                        .cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
                        .body(new MemberResponse(Long.toString(member.id()), member.displayName(), member.createdAt())))
                .onErrorResume(SignupService.Rejected.class, error -> Mono.just(error.problem().response()))
                .onErrorResume(error -> {
                    // 드라이버 오류 메시지에는 바인딩된 자격 증명이 포함될 수 있다.
                    log.error("회원 가입 실패. 예외 유형={}", error.getClass().getSimpleName());
                    return Mono.just(SignupProblem.MEMBER_SIGNUP_FAILED.response());
                });
    }

    /** UTF-8 JSON 객체 하나를 읽는다. JSON 구조가 유효할 때 필드별 첫 오류를 모아 한 번에 반환한다. */
    private static Input parse(byte[] bytes) {
        JsonNode root = readObject(bytes);
        if (root == null) {
            return Input.malformed();
        }
        var errors = new ArrayList<Map<String, String>>();
        String loginId = validate(root, "loginId", 4, 32, errors);
        String password = validate(root, "password", 15, 128, errors);
        String displayName = validate(root, "displayName", 1, 40, errors);
        root.propertyNames().stream().filter(name -> !FIELDS.contains(name))
                .forEach(name -> errors.add(fieldError(name, "UNKNOWN_FIELD")));
        return new Input(loginId.toLowerCase(Locale.ROOT), password, displayName, errors);
    }

    /** 가입과 로그인 모두 같은 UTF-8 및 JSON 객체 규칙을 적용한다. */
    static JsonNode readObject(byte[] bytes) {
        JsonNode root;
        try {
            root = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        } catch (CharacterCodingException | JacksonException error) {
            return null;
        }
        return root != null && root.isObject() ? root : null;
    }

    static String validate(JsonNode root, String field, int min, int max,
            List<Map<String, String>> errors) {
        JsonNode node = root.path(field);
        if (node.isMissingNode() || node.isNull()) {
            errors.add(fieldError(field, "REQUIRED"));
            return "";
        }
        if (!node.isString()) {
            errors.add(fieldError(field, "INVALID_STRING"));
            return "";
        }
        // 식별자와 표시 이름만 공백 규칙을 적용한다. 비밀번호는 사용자가 보낸 원문으로 해싱한다.
        String raw = node.stringValue();
        String value = switch (field) {
            case "loginId" -> EDGE_ASCII_SPACE.matcher(raw).replaceAll("");
            case "displayName" -> raw.strip();
            default -> raw;
        };
        if (value.codePoints().anyMatch(code -> code >= 0xd800 && code <= 0xdfff)
                || ("loginId".equals(field) && !LOGIN_CHARS.matcher(value).matches())
                || ("displayName".equals(field) && value.codePoints().anyMatch(Character::isISOControl))) {
            errors.add(fieldError(field, "INVALID_FORMAT"));
        } else {
            int length = value.codePointCount(0, value.length());
            if (length < min || length > max) {
                errors.add(fieldError(field, "OUT_OF_RANGE"));
            }
        }
        return value;
    }

    private record Input(String loginId, String password, String displayName, List<Map<String, String>> errors) {
        static Input malformed() {
            return new Input("", "", "", List.of(Map.of("code", "MALFORMED_JSON")));
        }
    }

    private record CsrfResponse(String headerName, String token,
                                @JsonInclude(JsonInclude.Include.NON_NULL) String memberId) {
    }

    private record MemberResponse(String memberId, String displayName, Instant createdAt) {
    }
}
