# Claude Code Project Context

FlowDux — Kotlin Multiplatform과 Dart/Flutter용 Redux 스타일 상태관리 라이브러리.

## 작업 규칙

1. **PR 리뷰 대응 후 반드시 PR에 코멘트 남기기**
   - 리뷰 코멘트 수정 완료 시 해당 코멘트에 답글 작성
   - 어떤 코멘트를 어떻게 대응했는지 명시

2. **테스트 우선 (Red-Green-Refactor)**
   - 가능하면 실패하는 테스트 먼저 작성
   - 수정 후 테스트 통과 확인
   - 변경한 모듈의 전체 테스트 실행 (명령은 아래 "빌드 & 테스트")

3. **Git 작업 규칙**: `docs/dev/git-workflow.md` 참조
   - 브랜치 네이밍, 커밋 메시지, GitHub 계정 확인, PR 타겟 브랜치, 릴리즈/핫픽스 프로세스가 정의되어 있음
   - `git push` / `gh pr create` / `git tag` 실행 시 훅(`.claude/hooks/git-workflow-guard.sh`)이 이 문서를 자동으로 보여줌

4. **이슈 작업 흐름**: `/issue-init` → 구현(또는 `/issue-auto`) → `/issue-review` → `/issue-retro`
   - 산출물은 `docs/issue/{이슈번호}/` (`plan.md`, `context.md` 등)
   - 회고에서 나온 반복 실수는 `.claude/mistakes.md`, 코드 규칙은 `.claude/rules/`에 누적
   - PR은 `/pr`, 리뷰·CI 대응은 `/pr-respond`, 릴리즈는 `/release`

## 프로젝트 구조

Gradle 프로젝트 이름과 디렉터리가 다르다. 매핑은 `settings.gradle.kts`가 기준.

| Gradle 프로젝트 | 디렉터리 | 내용 |
|---|---|---|
| `:kotlin:flowdux` | `kotlin/flowdux` | 코어 (Store, Reducer, Middleware, ExecutionStrategy) |
| `:kotlin:flowdux-timetravel` | `kotlin/timetravel` | 타임 트래블 디버깅 (`TimeTravelStore`) |
| `:kotlin:flowdux-remote-core` | `kotlin/remote/core` | 공유 액션 마커 |
| `:kotlin:flowdux-remote-client` | `kotlin/remote/client` | 클라이언트 미들웨어, 연결 인터페이스, 재연결 |
| `:kotlin:flowdux-remote-server` | `kotlin/remote/server` | 서버 미들웨어, 연결 인터페이스, 서버 패턴 |
| `:kotlin:flowdux-remote-serialization` | `kotlin/remote/serialization` | 코덱, kotlinx.serialization 바인딩, typed 연결 브리지 |
| `:kotlin:flowdux-remote-ktor` | `kotlin/remote/ktor` | Ktor WebSocket 구현 |
| `:kotlin:flowdux-remote-auth` | `kotlin/remote/auth` | 연결 인증 핸드셰이크 |
| `:kotlin:flowdux-remote-multiplexer` | `kotlin/remote/multiplexer` | 연결 하나에 여러 채널(room) 다중화 |
| `:kotlin:flowdux-remote-node-mediator` | `kotlin/remote/node-mediator` | 중앙 노드 ↔ 워커 노드 간 room 라우팅 (스케일아웃) |
| `:kotlin:flowdux-benchmark` | `kotlin/benchmark` | 벤치마크 (JVM 전용, 배포 안 함) |

- `kotlin/samples/flowdux/` — 코어 샘플: jvm, android, web, wasm, kmm
- `kotlin/samples/flowdux-remote/` — 리모트 샘플: shared, simple, multi-client, multi-room, multi-device, multiplexer, node-mediator, scaling, poker, auth, web
- `dart/flowdux/` — Dart 코어 (pub.dev `flowdux`)
- `dart/flowdux_flutter/` — Flutter 바인딩 (pub.dev `flowdux_flutter`): StoreScope, StoreProvider, StoreBuilder, StoreConsumer
- `build-logic/` — Gradle 컨벤션 플러그인
- `docs/guide/` — 사용자 가이드, `docs/design/` — 설계 문서, `docs/dev/` — 개발 프로세스

## 빌드 & 테스트

```bash
make setup     # git hooks 설치 (1회)
make lint      # spotlessCheck + detekt
make format    # spotlessApply

# Kotlin — CI와 동일한 명령 (JS/WASM 테스트는 CI에서 제외)
./gradlew :kotlin:flowdux:check -x jsTest -x wasmJsTest -x compileTestKotlinJs -x compileTestKotlinWasmJs
./gradlew :kotlin:flowdux-timetravel:check -x jsTest -x wasmJsTest -x compileTestKotlinJs -x compileTestKotlinWasmJs
./gradlew :kotlin:flowdux-remote-<module>:jvmTest   # core, client, server, serialization, ktor, auth, multiplexer, node-mediator

# Dart (dart/flowdux)
dart format --set-exit-if-changed . && dart analyze && dart test

# Flutter (dart/flowdux_flutter)
dart format --set-exit-if-changed . && flutter analyze --no-fatal-warnings && flutter test
```

Git hooks: pre-commit(`spotlessCheck`), commit-msg(Conventional Commits), pre-push(`detekt` + `compileKotlinJvm`).

## 릴리즈 배포

- **Kotlin (Maven Central)**: `io.github.chibimoons`, 태그 `x.y.z` push → GitHub Actions 자동 배포 (~25분). 상세: `docs/design/MAVEN_CENTRAL_PUBLISH.md`
- **Kotlin (JitPack — legacy)**: `com.github.chibimoons`, `jitpack.yml`로 JVM-only 빌드
- **Dart (pub.dev)**: `flowdux`와 `flowdux_flutter`는 버전이 서로 독립. 패키지별 태그 `flowdux-v<x.y.z>` / `flowdux_flutter-v<x.y.z>` push → `publish-dart.yml`이 해당 패키지만 배포. 태그 버전은 `pubspec.yaml`과 일치해야 함. 상세: `docs/design/PUBDEV_LOCAL_TEST.md`

## 핵심 개념

코어 (`kotlin/flowdux`)
- `FlowHolderAction` — 내부 액션의 Flow/Stream을 담는 액션
- `FlowActionDelivery` — `Emit`(기본, 미들웨어 우회) 또는 `Dispatch`(전체 파이프라인)
- `ExecutionStrategy` — takeLatest, takeLeading, sequential, debounce, throttle, retry 등. 체이닝 가능

리모트 액션
- `SharedAction` — 클라이언트·서버가 공유하는 액션의 마커 인터페이스
  - `ServerSharedAction` — 클라이언트 → 서버 (`SyncMiddleware`가 가로챔)
  - `ClientSharedAction` — 서버 → 클라이언트 (`SingleClientSyncMiddleware` 또는 `MultiClientSyncMiddleware`가 가로챔)
- `RoutedAction` — 멀티플렉서의 채널 라우팅용 와이어 포맷

리모트 연결
- `ClientConnection` / `ServerConnection` — raw 전송 추상화 (WebSocket, SSE 등)
- `TypedClientConnection` / `TypedServerConnection` — 문자열 대신 액션을 주고받는 typed 래퍼
- `ReconnectingClientConnection` — connect/disconnect를 반복할 수 있는 자동 재연결 연결
- `ActionCodec` — 액션 직렬화 인터페이스 (JSON encode/decode)
- `MessageCodec` — 와이어 레벨 메시지 프레이밍 인터페이스

리모트 서버
- 서버 패턴 (`kotlin/remote/server/.../pattern/`) — `PerClientServer`, `SharedStateServer`, `RoomServer`
- `AuthVerifier` — 사용자가 구현하는 인증 검증기 (JWT, API key 등)
- `CentralNodeManager` / `RoomRegistry` — room이 어느 노드에 있는지 추적하고 액션을 라우팅
