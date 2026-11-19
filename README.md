# rpg-auction

Spring WebFlux, R2DBC, PostgreSQL로 개발하는 RPG 아이템 경매장 백엔드입니다. 가상의 아이템과 Gold를 사용합니다.

Java 21과 Docker Compose를 준비한 뒤, Windows PowerShell에서 PostgreSQL과 앱을 시작합니다.

```powershell
docker compose up -d --wait
.\gradlew.bat bootRun
```

Spring Boot가 시작될 때 Flyway는 JDBC로 같은 PostgreSQL에 연결해 미적용 스키마 변경을 실행합니다. 앱의 평소 DB 접근에는 R2DBC를 사용합니다. 첫 SQL은 [V1__create_auction_schema.sql](src/main/resources/db/migration/V1__create_auction_schema.sql)입니다.

새 PowerShell에서 적용 이력과 초기 행을 확인합니다.

```powershell
docker compose exec -T postgres psql -U rpg_auction -d rpg_auction -c "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank;"
docker compose exec -T postgres psql -U rpg_auction -d rpg_auction -c "SELECT id, outstanding_gold FROM gold_supply;"
```

`version = 1`, `success = t`가 표시되면 V1이 적용된 것입니다. 새 DB에서 `gold_supply`의 초기 행은 `(1, 0)`입니다. 다음 스키마 변경은 새 버전 SQL 파일(예: `V2__add_due_auction_index.sql`)을 추가합니다.

로컬 기본 DB는 `127.0.0.1:5432/rpg_auction`입니다. DB 주소를 변경할 때는 `R2DBC_URL`과 `FLYWAY_URL`을 모두 같은 DB로 지정합니다. JDBC 주소는 `jdbc:postgresql://`, R2DBC 주소는 `r2dbc:postgresql://`로 시작합니다. 계정은 `R2DBC_USERNAME`, `R2DBC_PASSWORD`로 지정할 수 있고, 마이그레이션 전용 계정이 필요하면 `FLYWAY_USER`, `FLYWAY_PASSWORD`를 사용합니다.

### 테스트에서 마이그레이션 확인

Docker가 실행 중일 때 다음 명령을 실행합니다. Testcontainers가 별도 PostgreSQL 17을 시작하고 Flyway와 R2DBC를 모두 그 컨테이너에 연결합니다. Compose DB를 미리 시작할 필요는 없습니다.

```powershell
.\gradlew.bat test --tests "*PostgresConnectionTest"
```

테스트는 R2DBC로 `SELECT 1`, V1 적용 이력, `gold_supply` 초기값을 확인합니다. 중복 `OPEN` 경매, 처리 시각 없는 마감, 다른 회원의 입찰을 가리키는 성공 결과도 PostgreSQL이 거절하는지 확인합니다. 전체 빌드는 `.\gradlew.bat build`로 실행합니다.

- [개발 워크플로](docs/development-workflow.md)에서 GitHub 이슈, Git, PR, CI 규칙과 최초 GitHub 설정을 확인할 수 있습니다.
- [입찰 요구사항](docs/bidding-requirements.md)에는 합의된 동작과 DB 설계에서 결정할 사항을 기록합니다.
- [ERD·DB 쓰기 경로](docs/bidding-db-design.md)에서 테이블 구조와 트랜잭션 설계를 확인할 수 있습니다.
- [에이전트 작업 규칙](AGENTS.md)은 사용자와 AI의 협업 범위를 정의합니다.
