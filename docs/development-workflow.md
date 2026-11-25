# 개발 워크플로

## GitHub 이슈

- 기능, 버그, 설계 결정처럼 따로 추적할 작업은 시작 전에 GitHub 이슈에 기록한다. 이슈 하나에 검증 가능한 목표 하나를 두고 작업 범위와 완료 조건을 적는다. 작은 수정이 이미 진행 중인 이슈나 PR의 범위에 속하면 그곳에 반영한다.
- 열린 이슈를 작업 목록으로 사용한다. 작업을 시작할 때 담당자를 지정하고, 범위나 의존성이 바뀌거나 진행이 막히면 이슈에 기록한다. 이슈가 여러 PR에 걸쳐 있으면 중간 PR에서는 `#123`으로 참조하고 이슈를 열어 둔다. 완료 조건을 충족하는 마지막 PR 본문에 `Closes #123`을 써서 기본 브랜치에 병합될 때 닫는다. PR이 없는 작업은 결과나 닫는 이유를 이슈에 남긴다.

## 브랜치와 커밋

- `main`은 통합 브랜치다. 최신 `main`에서 짧게 쓰는 작업 브랜치를 만들고 PR로 병합한다. 장기 `develop` 브랜치는 두지 않는다. 브랜치 이름은 `<type>/<short-slug>`를 쓴다. 예를 들어 `test/postgres-connection`이다.
- 선행 작업이 있는 경우 해당 PR의 [작업 단위 완료](#작업-단위-완료-확인)를 확인한 뒤 구현을 시작한다. 후속 이슈를 미리 기록했다면 선행 PR과 대기 이유를 적는다.
- 작업을 시작할 때 기존 변경을 먼저 확인한다. 깨끗한 작업 트리라면 `git switch main`, `git pull --ff-only`, `git switch -c test/postgres-connection` 순서로 시작할 수 있다. 이미 변경이 있다면 그 변경을 보존한 상태에서 작업 브랜치를 정한다.
- 커밋은 한 가지 의도를 담고, 파일을 골라 스테이징한 뒤 `git diff --cached`로 확인한다. 커밋과 PR 제목은 `<type>: <변경 요약>` 형식을 사용한다. 유형은 `feat`, `fix`, `test`, `refactor`, `docs`, `build`, `ci`, `chore` 중에서 고른다. 예를 들어 `test: verify PostgreSQL connection`이다.
- 최신 `main`이 필요하면 먼저 `git fetch origin`을 실행한다. 이미 푸시한 작업 브랜치에는 `origin/main`을 병합한다. 로컬에만 있는 작업 브랜치는 필요할 때 리베이스할 수 있다. `main`과 공유 브랜치는 강제 푸시하지 않는다.

## PR과 병합

1. 한 PR에 하나의 목적을 담는다. 작업 중 의견이 필요하면 Draft PR을 사용하고, 관련 이슈를 PR 본문에 연결한다.
2. PR에 변경 의도, 검증 명령과 실제 결과, 확인하지 못한 항목을 기록한다. 동작이 바뀌면 정상 사례와 해당 실패 사례를 검토한다. DB 변경은 데이터 영향과 되돌리거나 수정할 방법까지 적는다.
3. [리뷰와 재검토](#리뷰와-재검토) 절차를 진행하고, 병합 전에 대상 브랜치와 충돌 여부를 확인한다. 혼자 작업할 때는 소유자가 PR diff를 직접 검토하고 기록한다. 별도 리뷰어가 있는 공동 작업에서는 작성자 외 한 명이 검토한다. AI 리뷰는 이 판단을 보조한다.
4. 병합을 요청할 때 PR 링크, 최신 CI 결과, 복사할 [제목과 Description](#squash-제목과-description)을 제시한다. 소유자가 이 내용을 확인하고 `main`으로 Squash merge한다.
5. 소유자가 Squash merge 완료를 알리면 [병합 후 절차](#작업-단위-완료-확인)를 이어서 수행한다. 병합한 변경을 되돌릴 때는 이력을 유지하도록 revert PR을 연다.

### 리뷰와 재검토

백엔드와 프론트 PR에 같은 절차를 적용한다. 이 저장소의 자동 리뷰는 ChatGPT Work 리뷰 에이전트가 담당한다.

1. 일반 PR을 열거나 Draft PR을 `Ready for review`로 전환한 뒤 PR에서 현재 커밋의 Work 리뷰를 확인한다. 리뷰가 아직 게시되지 않았으면 Work의 해당 실행 상태를 확인한다. 수동 검토를 진행했다면 PR의 `검토`에 기록한다.
2. 개발 담당 Codex가 지적의 발생 조건과 영향을 코드나 테스트로 확인한다. 확인된 결함을 수정하고 관련 테스트를 실행한 뒤, 같은 작업 브랜치에 수정 커밋을 푸시한다. 지적이 달린 원래 GitHub 인라인 스레드에 아래 형식으로 답글을 남긴다. 반영하지 않은 지적은 같은 스레드에 사유를 설명한다. 합의한 요구사항이나 API 계약을 바꿔야 하면 먼저 소유자와 논의한다.

   ```text
   [개발 · Codex] 수정 반영 — <커밋 SHA>
   - 변경 내용 <무엇을 수정했는지>
   - 검증 <실제로 실행한 테스트와 결과. 미실행이면 사유>
   ```

3. 새 푸시가 올라오면 최신 커밋에 대한 코드 리뷰와 CI를 확인한다. Work 리뷰 에이전트는 이전 지적의 해결과 수정으로 생긴 회귀를 검토하고, 자신이 남긴 스레드 중 해결을 검증한 스레드를 `Resolve`한다. 다른 리뷰어가 남긴 스레드는 해당 리뷰어에게 재검토와 `Resolve`를 요청한다. 수정이 더 필요하면 2단계로 돌아간다. 리뷰나 검사 도중 커밋이 추가되면 최신 커밋 기준으로 다시 확인한다.
4. 같은 최신 커밋에서 리뷰가 완료되고 적용 대상 CI가 통과하며 남은 수정 사항이 해결되면 병합 준비로 전환한다. PR의 `검토`에 검토한 커밋, 리뷰 결과, 반영한 지적과 남은 위험을 기록한다.

`Build and test`는 `main` 대상 PR에서 확인한다. 프론트 코드나 프론트 CI가 감시하는 공유 파일을 변경하면 `Frontend build and test`도 확인한다. 백엔드와 프론트의 연결 동작이 바뀌면 변경된 사용자 흐름을 실제 API에 연결해 검증한다. [프론트엔드 작업 워크플로](monorepo-development-design.md#프론트엔드-작업-워크플로)

### Squash 제목과 Description

백엔드와 프론트 PR에서 같은 형식을 쓴다. **제목**은 `<type>: <변경 요약>` 형식의 PR 제목을 사용한다. **Description**은 PR 본문의 변경·검증 요약을 사용한다. 실제 결과와 생략한 검증의 이유를 적는다. 이슈의 완료 조건을 충족하는 마지막 PR에는 PR 본문과 Squash Description에 `Closes #번호`를 넣는다.

```markdown
## 변경

- 무엇을 바꿨는지와 변경 이유

## 검증

- 실제로 실행한 명령과 결과
- 실행하지 못한 검증과 이유가 있으면 기록

Closes #123
```

### 작업 단위 완료 확인

사용자가 Squash merge 완료를 알리면 백엔드와 프론트에 같은 순서로 아래 절차를 수행한다. 완료 알림을 후속 확인과 해당 작업 브랜치 정리 요청으로 간주한다. 먼저 GitHub에서 PR이 `main`에 병합됐는지 확인하고 PR 번호, 병합 커밋 SHA, 병합 당시 작업 브랜치의 마지막 커밋 SHA를 기록한다. 병합을 확인할 수 없으면 PR 상태를 보고하고 후속 절차를 보류한다.

1. **로컬 `main` 갱신.** `git fetch origin`으로 원격 참조를 갱신하고 병합 커밋이 `origin/main` 이력에 포함됐는지 확인한다. `git switch main`과 `git merge --ff-only origin/main`으로 갱신한 뒤 두 참조가 일치하는지 확인한다. 기존 변경을 보존할 수 없거나 fast-forward가 불가능하면 원인을 보고한다. 반영된 커밋의 제목과 Description을 준비한 내용과 대조한다.
2. **연결 이슈 확인.** 완료 조건을 충족한 마지막 PR이면 이슈가 닫혔는지 확인한다. 후속 PR이 예정돼 있으면 이슈가 열려 있는지와 이슈에 기록된 남은 범위를 확인한다. 연결 이슈가 없으면 그 사실을 기록한다.
3. **병합 후 CI 확인.** 실제 병합 커밋 또는 그 커밋을 포함하는 이후 `main` 푸시에서 백엔드 `Build and test`를 확인한다. 병합된 변경 경로가 프론트 CI 대상이면 `Frontend build and test`도 확인한다. 실행 중이면 완료까지 확인하고, 결과와 실행 링크를 남긴다. 실패하거나 실행을 확인할 수 없으면 원인과 남은 검증을 기록한다.
4. **작업 브랜치 확인.** 해당 작업 브랜치가 로컬과 GitHub에 각각 남아 있는지 확인한다. 열린 PR이 해당 저장소의 브랜치를 `head` 또는 `base`로 사용하면 보존하고 해당 PR을 보고한다. 이미 자동 삭제된 위치는 정리 완료로 기록한다. [GitHub 브랜치 삭제 동작](https://docs.github.com/en/pull-requests/how-tos/commit-changes/managing-branches-within-your-repository#deleting-a-branch)
5. **병합된 작업 브랜치 삭제.** 로컬과 GitHub에서 브랜치가 가리키는 SHA를 각각 확인한다. 병합 당시 PR의 마지막 SHA와 일치하거나 해당 PR에 포함된 커밋인 위치에서만, 확인한 SHA를 삭제 조건으로 사용한다. 선행 설계 브랜치에도 같은 기준을 적용한다. `main`, 병합되지 않은 커밋이 있는 브랜치, 보존할 로컬 변경이 있는 브랜치는 유지한다.
   - 로컬에서는 `git worktree list --porcelain`으로 작업 트리를 확인한다. 연결된 작업 트리가 있거나 다른 세션과 로컬 저장소를 동시에 사용하는 경우 로컬 삭제를 보류한다. 단독으로 사용 중이고 삭제할 브랜치가 체크아웃돼 있지 않으면 `git update-ref -d refs/heads/<branch> <sha>`로 삭제한다. 삭제가 성공하면 해당 브랜치의 로컬 설정도 정리한다.
   - GitHub에서는 `git push --force-with-lease=refs/heads/<branch>:<sha> origin :refs/heads/<branch>`로 검증한 SHA의 참조만 삭제한다.
   - 삭제 시점에 SHA가 달라져 거부되면 그 위치를 보존하고 이유를 보고한다. 정리 후 남은 로컬·GitHub 브랜치와 `main`의 현재 SHA를 확인한다.

병합 반영, 이슈와 CI 결과, 브랜치 정리 결과를 함께 보고한다. 완료 기준을 충족한 뒤 해당 변경에 의존하는 다음 작업 단위를 시작한다.

## 검증

| 검증 | Windows PowerShell | Linux / macOS |
| --- | --- | --- |
| 빌드 및 테스트 | `.\gradlew.bat --no-daemon build` | `bash ./gradlew --no-daemon build` |
| 개발 DB 설정 | `docker compose -f compose.yaml config --format json` | `docker compose -f compose.yaml config --format json` |
| 시나리오 DB 설정 | `docker compose -f compose.scenario.yaml config --format json` | `docker compose -f compose.scenario.yaml config --format json` |
| 커밋 전 공백 검사 | `git diff --cached --check` | `git diff --cached --check` |

Java 21과 Gradle Wrapper를 사용한다. Wrapper에서 Java 경로 오류가 나면 `JAVA_HOME`이 Java 21 JDK 설치 디렉터리를 가리키는지 확인한다. PostgreSQL 통합 테스트에는 동작하는 Docker가 필요하며, 테스트 DB는 Testcontainers가 시작한다. Compose는 로컬 개발용 DB다. Docker를 쓸 수 없는 로컬 환경에서는 검증 누락을 PR에 적고, 통합 테스트를 포함한 CI 결과를 병합 전에 확인한다.

DB 동작에 의존하는 변경은 실제 PostgreSQL 통합 테스트로 검증한다. 테스트는 독립된 데이터를 사용한다. CI에서 Docker가 없을 때 DB 테스트를 자동으로 생략하지 않는다.

CI는 `main`으로 향하는 PR과 `main`에 반영된 커밋에서 실행한다. 두 Compose 파일을 각각 단독으로 해석해 개발 DB와 시나리오 DB의 프로젝트 이름과 PostgreSQL 데이터에 연결되는 볼륨 이름이 서로 다른지 확인한다. Wrapper JAR, Docker 엔진, Gradle 빌드 및 테스트도 검증한다. 저장소 비밀이나 운영 DB가 필요하지 않다. 실제 자격 증명, 로컬 DB 데이터, IDE 설정, 빌드 결과는 커밋하지 않는다. Compose의 기본 계정은 로컬 개발에서만 사용한다.

CI 건너뛰기 지시를 커밋 메시지에 넣지 않는다. 필수 검사는 조건으로 생략하거나 `continue-on-error`로 실패를 숨기지 않는다. 일시적인 CI 장애는 다시 실행하고, 변경이 원인이면 수정한 뒤 통과를 확인한다. CI, 빌드, 테스트 설정을 바꾸면 소유자가 기존 검사가 약해지거나 빠지지 않았는지 확인한다.

액션은 공식 릴리스의 전체 커밋 SHA로 고정한다. 액션, JDK, Gradle, 주요 의존성 변경은 별도 PR에서 변경 이유와 검증 결과를 기록한다. Wrapper 배포판을 바꿀 때는 공식 SHA-256도 함께 갱신한다. 권고 수준의 절차를 예외적으로 적용하기 어렵다면 소유자가 PR에 사유, 범위, 대체 검증을 기록한다. 필수 CI와 데이터 불변식은 그대로 적용한다.

## GitHub 최초 설정

저장소 소유자가 **Settings → General → Features**에서 Issues가 활성화되어 있는지 확인한다. 기본 브랜치는 `main`을 사용한다. **Settings → General → Pull Requests**에서 Squash merge만 허용하고 기본 커밋 제목을 PR 제목으로 설정한다. 병합된 브랜치 자동 삭제도 켠다.

**Settings → Rules → Rulesets**에서 브랜치 규칙을 만들고 적용 상태를 **Active**로 둔다. `main`을 대상으로 PR 필수, 대화 해결 필수, 삭제 및 강제 푸시 금지를 설정한다. 1인 개발 중에는 필수 승인 수를 0으로 둔다. 고정 리뷰어가 생기면 실제 리뷰 관행에 맞춰 1인 승인과 오래된 승인 무효화를 적용할 수 있다. 상시 우회 대상은 두지 않는다.

초기 앱과 이 워크플로가 아직 로컬 변경으로만 있다면, 현재 변경을 검토한 후 `git switch -c build/project-bootstrap`으로 작업 브랜치에 가져간다. 필요한 파일만 커밋해 푸시하고 `main`을 대상으로 첫 PR을 연다.

첫 PR의 CI가 통과하면 GitHub Actions가 등록한 `Build and test` 작업을 필수 상태 검사로 지정하고, 브랜치가 최신 상태여야 병합할 수 있도록 설정한다. 가능한 경우 검사 출처를 GitHub Actions로 제한한다. 첫 PR도 녹색 결과를 확인한 뒤 병합한다. 저장소 플랜에서 규칙을 강제할 수 없다면 같은 기준을 소유자가 수동으로 적용한다. 작업 이름을 바꿀 때는 새 검사가 등록되고 규칙이 새 이름을 요구하는 순서로 전환한다.

참고 자료는 [이슈와 PR 연결](https://docs.github.com/en/issues/tracking-your-work-with-issues/using-issues/linking-a-pull-request-to-an-issue), [GitHub ruleset 규칙](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-rulesets/available-rules-for-rulesets), [필수 상태 검사 문제 해결](https://docs.github.com/en/pull-requests/how-tos/merge-and-close-pull-requests/troubleshooting-required-status-checks), [GitHub Actions 보안](https://docs.github.com/en/actions/reference/security/secure-use), [Gradle Wrapper 검증](https://github.com/gradle/actions/blob/main/docs/wrapper-validation.md), [Gradle 배포판 체크섬](https://gradle.org/release-checksums/)을 참조한다.
