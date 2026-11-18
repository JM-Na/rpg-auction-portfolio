# rpg-auction

Spring WebFlux, R2DBC, PostgreSQL로 개발하는 RPG 아이템 경매장 백엔드입니다. 가상의 아이템과 Gold를 사용합니다.

Java 21과 Docker Compose를 준비하고, Windows PowerShell에서 실행합니다.

```powershell
docker compose up -d --wait
.\gradlew.bat bootRun
```

로컬 DB는 `127.0.0.1:5432`를 사용합니다. 앱의 연결 설정은
`R2DBC_URL`, `R2DBC_USERNAME`, `R2DBC_PASSWORD`로 바꿀 수 있습니다.

현재 앱에는 공개 API가 없습니다. Docker가 실행 중일 때 `.\gradlew.bat build`를 실행하면 Testcontainers가 별도의 PostgreSQL 17을 띄우고 Spring의 R2DBC로 `SELECT 1`을 검증합니다.

- [개발 워크플로](docs/development-workflow.md)에서 GitHub 이슈, Git, PR, CI 규칙과 최초 GitHub 설정을 확인할 수 있습니다.
- [입찰 요구사항](docs/bidding-requirements.md)에는 합의된 동작과 DB 설계에서 결정할 사항을 기록합니다.
- [에이전트 작업 규칙](AGENTS.md)은 사용자와 AI의 협업 범위를 정의합니다.
