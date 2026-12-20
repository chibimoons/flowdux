# 작업계획서 — 이슈 #291: dispatch 순서 보장

## 개요

`Store.dispatch()`가 호출 순서를 보존하지 않아 리듀서에 액션이 뒤섞여 도착한다. 순서 보장을 스토어 기본 동작으로 만들고(A안), 병렬 실행은 `concurrent()` 전략으로 선택하게 한다. 끝나지 않는 `FlowHolderAction`이 처리 자리를 차지해 스토어가 멈추는 문제(#292)의 본 수정도 같은 변경에 포함한다.

## 브랜치 정보

- 브랜치: `fix/291-ordered-dispatch`
- 타겟: `develop`
- 유형: `fix`
- 스코프: `flowdux`

## 전체 단계

| PR | 범위 | 상태 |
|----|------|------|
| 1. 코어 | 순서 보장 파이프라인, `FlowHolderAction` 자리 미점유, `concurrent()` 병렬 시작 | 이 PR |
| 2. 리모트 | 연결별 송신 순서(스토어 안의 flow로), 수신 backpressure, 멀티 클라이언트·멀티플렉서·노드 중재 경로 확인 | ⏳ 대기 |
| 3. 문서·릴리즈 | 가이드 문서, 벤치마크, 1.19.0 | ⏳ 대기 |

## 수정 대상 (PR 1)

| # | 파일 | 변경 내용 | 이유 |
|---|------|----------|------|
| 1 | `kotlin/flowdux/.../Store.kt` | `dispatch()`가 큐에 바로 넣음. 단일 소비 루프가 액션을 순서대로 시작. 세마포어로 동시 처리 수 제한, `FlowHolderAction`은 자리 반납 | 순서 보장, #292 |
| 2 | `kotlin/flowdux/.../ExecutionStrategy.kt` | `Concurrent`가 프로세서 실행 전 `yield()` | 순서를 포기하는 대신 병렬 시작 |
| 3 | `kotlin/flowdux/.../DispatchOrderTest.kt` | 순서·자리 계산 테스트 8개 (`Dispatchers.Default`) | 기존 테스트가 `runTest`라 문제를 잡지 못함 |
| 4 | `kotlin/remote/server/.../MultiClientStore.kt` | 1.18.1 핫픽스의 `concurrency = Int.MAX_VALUE` 제거 | 본 수정으로 불필요 |

## 검증 방법

- `./gradlew jvmTest` (전 모듈)
- `./gradlew spotlessCheck detekt`
- `SharedStateServerTest`의 15명·200명 접속 테스트가 우회 없이 통과

## 진행 상태

| Step | 상태 | 비고 |
|------|------|------|
| 실패 테스트 작성 | ✅ 완료 | 8개 중 5개가 수정 전 실패 |
| 코어 구현 | ✅ 완료 | |
| 핫픽스 우회 제거 | ✅ 완료 | |
| 전체 테스트·린트 | ✅ 완료 | JVM 전 모듈 통과, iOS 컴파일 확인 |
