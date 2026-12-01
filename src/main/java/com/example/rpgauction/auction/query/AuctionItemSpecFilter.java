package com.example.rpgauction.auction.query;

import java.math.BigInteger;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.util.MultiValueMap;

/** 공개 경매 검색의 강화·옵션 입력을 SQL과 커서가 공유하는 조건으로 정규화한다. */
record AuctionItemSpecFilter(Integer minEnhancement, Integer maxEnhancement, Boolean hasOptions, List<Option> options) {

    private static final Set<String> OPTION_CODES = Set.of("ATTACK_POWER", "CRITICAL_RATE");

    static AuctionItemSpecFilter from(MultiValueMap<String, String> params) {
        Integer min = enhancement(params, "minEnhancement");
        Integer max = enhancement(params, "maxEnhancement");
        if (min != null && max != null && min > max) {
            throw new InvalidFilter("maxEnhancement", "INVALID_RANGE");
        }

        Boolean hasOptions = switch (params.containsKey("hasOptions")
                ? Objects.toString(params.getFirst("hasOptions"), "") : null) {
            case null -> null;
            case "true" -> true;
            case "false" -> false;
            default -> throw new InvalidFilter("hasOptions", "INVALID_BOOLEAN");
        };
        List<String> rawOptions = params.getOrDefault("option", List.of());
        if (rawOptions.size() > OPTION_CODES.size()) {
            throw new InvalidFilter("option", "TOO_MANY_OPTIONS");
        }
        var options = new TreeMap<String, Option>();
        for (String raw : rawOptions) {
            String[] parts = Objects.toString(raw, "").split(":", -1);
            if (parts.length != 2 || !OPTION_CODES.contains(parts[0]) || !isAsciiInteger(parts[1])) {
                throw new InvalidFilter("option", "INVALID_OPTION");
            }
            var value = new BigInteger(parts[1]);
            if (value.signum() <= 0 || value.compareTo(BigInteger.valueOf(10_000)) > 0) {
                throw new InvalidFilter("option", "INVALID_OPTION");
            }
            String code = parts[0];
            if (options.putIfAbsent(code, new Option(code, value.intValue())) != null) {
                throw new InvalidFilter("option", "DUPLICATE_OPTION");
            }
        }

        if (!options.isEmpty()) {
            if (Boolean.FALSE.equals(hasOptions)) {
                throw new InvalidFilter("hasOptions", "CONFLICTING_FILTERS");
            }
            // 각 옵션 조건 자체가 행 존재를 요구하므로 명시적인 true는 같은 조건으로 정규화한다.
            hasOptions = null;
        }
        return new AuctionItemSpecFilter(min, max, hasOptions, List.copyOf(options.values()));
    }

    boolean isActive() {
        return minEnhancement != null || maxEnhancement != null || hasOptions != null || !options.isEmpty();
    }

    private static Integer enhancement(MultiValueMap<String, String> params, String field) {
        if (!params.containsKey(field)) {
            return null;
        }
        String raw = Objects.toString(params.getFirst(field), "");
        if (!isAsciiInteger(raw)) {
            throw new InvalidFilter(field, "INVALID_INTEGER");
        }
        var value = new BigInteger(raw);
        if (value.compareTo(BigInteger.valueOf(15)) > 0) {
            throw new InvalidFilter(field, "OUT_OF_RANGE");
        }
        return value.intValue();
    }

    private static boolean isAsciiInteger(String raw) {
        return raw.matches("[0-9]+");
    }

    record Option(String code, int minimum) {
    }

    static final class InvalidFilter extends IllegalArgumentException {
        final String field;
        final String code;

        InvalidFilter(String field, String code) {
            this.field = field;
            this.code = code;
        }
    }
}
