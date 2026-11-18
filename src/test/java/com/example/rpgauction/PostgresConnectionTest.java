package com.example.rpgauction;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.r2dbc.R2dbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.test.StepVerifier;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class PostgresConnectionTest {

    @Container
    @ServiceConnection(type = R2dbcConnectionDetails.class)
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17");

    @Autowired
    private DatabaseClient databaseClient;

    @Test
    void executesQueryAgainstPostgres() {
        StepVerifier.create(databaseClient.sql("SELECT 1 AS result")
                        .map(row -> row.get("result", Integer.class))
                        .one())
                .expectNext(1)
                .expectComplete()
                .verify(Duration.ofSeconds(10));
    }
}
