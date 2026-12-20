# 컨텍스트 — 이슈 #291: dispatch 순서 보장

## 배경

- `dispatch()`가 호출마다 코루틴을 띄워 랑데부 채널에 보냈고, `flatMapMerge`가 액션별 처리를 동시에 시작했다. 멀티스레드 디스패처에서는 두 지점 모두 순서를 보존하지 않는다.
- `sequential()`은 `Mutex`일 뿐이라 락을 잡으러 오는 순서 자체가 dispatch 순서가 아니었다.
- 리모트 모듈의 수신·송신·상태 동기화가 모두 이 경로를 타서, 순서대로 도착한 액션이 뒤섞이고 `serve`의 마지막 동기화가 낡은 상태로 끝날 수 있었다.

## 관련 자료

- GitHub 이슈: #291, #292
- 관련 코드: `kotlin/flowdux/src/commonMain/kotlin/io/flowdux/Store.kt`, `ExecutionStrategy.kt`

## 결정 사항

| # | 결정 | 이유 | 날짜 |
|---|------|------|------|
| 1 | A안: 순서 보장을 스토어 기본 동작으로, 병렬은 `concurrent()`로 선택 | 순서가 깨지는 쪽이 기본이면 사용자가 알아채기 어렵다. 스토어 옵션(B안)은 채택하지 않음 | 2026-12-11 |
| 2 | 리스너·송신을 스토어 파이프라인 밖으로 빼지 않는다 | 수명·에러·로깅을 flow 하나로 묶는 기존 설계 유지 | 2026-12-11 |
| 3 | `FlowHolderAction`은 작업이 아니라 스트림이므로 처리 자리를 차지하지 않는다 | 연결 리스너가 자리를 다 써서 스토어가 멈추는 문제(#292) 해결 | 2026-12-11 |
| 4 | dispatch 큐는 `Channel.UNLIMITED` | `dispatch()`는 suspend가 아니어서 호출자를 막을 수도, 액션을 버릴 수도 없다. 기존 구현도 코루틴을 무제한으로 띄워 사실상 무제한이었다 | 2026-12-20 |

## 보장 범위

- 프로세서가 없거나 suspend하지 않는 액션은 dispatch 순서대로 리듀서에 도달한다.
- suspend하는 프로세서는 뒤 액션에 추월당할 수 있다. 순서가 필요하면 `sequential()`을 쓴다.
- `concurrent()`를 붙인 액션은 순서를 보장하지 않는다.

## 리뷰에서 추가된 동작

- `Dispatch` 전달 스트림의 내부 액션은 큐에 64개가 쌓이면 스트림이 대기한다 (suspend할 수 있는 경로에만 backpressure). 리모트 리스너의 수신도 이 경로라 네트워크까지 backpressure가 걸린다.
- dispatch된 액션 하나에 대해, 체인의 각 위치에서 동시에 진행되는 단계 수를 `concurrency`로 제한한다 (이전 `flatMapMerge(concurrency)` 체인과 같은 범위). 뒤 위치가 막히면 앞 위치까지 대기가 전달된다. 내보낸 `FlowHolderAction`은 한도를 쓰지 않는다.
- 에러 복구(`ErrorProcessor`)도 처리 자리를 하나 쓴다.
- 스코프가 끝나면 스토어도 닫힌다. 닫힌 뒤 dispatch는 버려지고 로거에 보고된다.

## 제약 조건·미해결

- 결정 4에 맞춰 `.claude/rules/kotlin-concurrency.md`의 "`Channel.UNLIMITED` 지양" 규칙에 예외(suspend가 아닌 진입점의 큐)를 추가했다.
- `connection.send`가 suspend하면 송신 순서가 여전히 섞인다. 리모트 PR에서 다룬다.
- 순서를 기다린 프로세서가 받는 `state` 인자는 대기 시작 시점의 스냅샷이다 (기존 동작).
- 미들웨어 하나가 내보낸 액션 중 동시에 뒤 단계를 지나는 수는 `concurrency`로 제한된다. 넘으면 내보내는 쪽이 대기한다 (이전 `flatMapMerge(concurrency)`와 같은 backpressure).
- 처리 자리는 "셈에 드는 작업"이 모두 끝나면 반납한다. `FlowHolderAction`과 거기서 나온 액션은 셈에 들지 않는다. 프로세서가 스트림을 내보낸 뒤에도 일하는 동안은 자리를 유지한다.
