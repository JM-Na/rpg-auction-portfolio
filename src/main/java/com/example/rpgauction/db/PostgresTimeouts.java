package com.example.rpgauction.db;

import java.time.Duration;

import io.r2dbc.spi.R2dbcException;

/** 경매 쓰기 요청의 응답 시한과 PostgreSQL 트랜잭션 제한을 함께 처리한다. */
public final class PostgresTimeouts {

    private static final String TRANSACTION_TIMEOUT = "25P04";
    private static final String CONNECTION_FAILURE = "08006";
    private static final Duration DATABASE_CLEANUP_DELAY = Duration.ofMillis(50);

    /** 타임아웃 계산과 분류는 인스턴스 상태를 사용하지 않는다. */
    private PostgresTimeouts() {
    }

    /** 앱 타이머가 응답을 결정한 뒤 남은 SQL과 락을 정리할 DB 제한을 계산한다. */
    public static long cleanupTimeoutMillis(long remainingNanos) {
        return Duration.ofNanos(remainingNanos).plus(DATABASE_CLEANUP_DELAY).toMillis();
    }

    /** DB가 타임아웃 코드를 전달하거나, 시한에 도달한 뒤 연결 실패만 전달하는 경우를 구분한다. */
    public static boolean isProcessingTimeout(Throwable error, long deadlineNanos) {
        // 커밋 중 세션이 종료되면 드라이버가 25P04 대신 08006만 전달할 수 있다.
        return hasSqlState(error, TRANSACTION_TIMEOUT)
                || (deadlineNanos - System.nanoTime() <= 0 && hasSqlState(error, CONNECTION_FAILURE));
    }

    /** Spring의 예외 래핑을 고려해 원인 체인에서 PostgreSQL SQLSTATE를 찾는다. */
    public static boolean hasSqlState(Throwable error, String sqlState) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof R2dbcException r2dbc && sqlState.equals(r2dbc.getSqlState())) {
                return true;
            }
        }
        return false;
    }
}
