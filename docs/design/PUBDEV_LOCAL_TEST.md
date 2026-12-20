# pub.dev 배포 전 테스트 가이드

pub.dev 배포 전에 로컬에서 패키지를 검증합니다.

## 원클릭 테스트 스크립트

프로젝트 루트에서 실행:

```bash
./scripts/test-pubdev.sh
```

---

## ✅ 성공 (배포 가능)

```
========================================
✅ 테스트 통과 (path dependency 경고 있음)
========================================

코드 품질은 문제 없습니다. 배포 전 다음 작업 필요:

📦 배포 절차 (패키지별 태그 → GitHub Actions 자동 배포):

1. flowdux_flutter/pubspec.yaml의 flowdux 의존성이 hosted 버전인지 확인:
   flowdux: ^X.X.X  # path 의존성이면 CI가 배포를 거부함

2. 버전 bump가 머지된 커밋에 패키지별 태그 push (flowdux 먼저):
   git tag flowdux-v<version> && git push origin flowdux-v<version>
   git tag flowdux_flutter-v<version> && git push origin flowdux_flutter-v<version>

   태그 버전은 해당 패키지 pubspec.yaml의 version과 같아야 합니다.
```

**핵심**: 모든 ✅ 체크 통과, path dependency 경고만 있음

---

## ❌ 실패 (배포 금지)

```
   ❌ 분석 실패 (에러 발견)
   error - lib/src/store.dart:42:5 - Undefined name 'foo'

========================================
❌ 실패: 위 오류를 수정 후 다시 테스트하세요.
========================================
```

**핵심**: `error •` 가 있으면 실패

---

## 검증 항목

| 항목 | 통과 | 실패 |
|------|------|------|
| `dart analyze` | error 없음 | error 있음 |
| `dart test` | All tests passed | 테스트 실패 |
| `dart pub publish --dry-run` | 0 warnings | error 있음 |
| path dependency 경고 | ⚠️ 정상 (개발 중) | - |

---

## 수동 테스트

### flowdux 패키지

```bash
cd dart/flowdux

dart pub get
dart analyze              # error만 확인 (info/warning 무시)
dart test
dart pub publish --dry-run
```

### flowdux_flutter 패키지

```bash
cd dart/flowdux_flutter

flutter pub get
flutter analyze           # error만 확인
flutter test
flutter pub publish --dry-run  # path dependency 경고는 정상
```

---

## 배포 (패키지별 태그)

`flowdux`와 `flowdux_flutter`는 버전이 서로 독립이며, **태그 하나가 패키지 하나를 배포**합니다.
태그를 push하면 `.github/workflows/publish-dart.yml`이 해당 패키지만 pub.dev에 배포합니다.

| 태그 | 배포 대상 |
|------|----------|
| `flowdux-v<x.y.z>` | `dart/flowdux` |
| `flowdux_flutter-v<x.y.z>` | `dart/flowdux_flutter` |

```bash
# 버전 bump PR이 머지된 커밋에서
git tag flowdux-v0.3.3 && git push origin flowdux-v0.3.3
git tag flowdux_flutter-v0.3.1 && git push origin flowdux_flutter-v0.3.1
```

워크플로우가 배포 전에 검증하는 것:

- 태그 버전이 해당 패키지 `pubspec.yaml`의 `version`과 같은지 (다르면 실패)
- `flowdux_flutter`가 `flowdux`를 `path:`로 의존하지 않는지 (path 의존성이면 실패)
- 해당 버전이 이미 pub.dev에 있는지 (있으면 배포를 건너뛰고 성공 처리 — 재실행 안전)

### 두 패키지를 함께 릴리즈할 때

`flowdux_flutter`가 새 `flowdux` 버전에 의존한다면 순서가 중요합니다.

1. `flowdux-v<x.y.z>` 태그 push → 워크플로우 성공 및 pub.dev 반영 확인
2. `flowdux_flutter/pubspec.yaml`의 `flowdux: ^<x.y.z>` 제약이 방금 배포한 버전을 가리키는지 확인
3. `flowdux_flutter-v<x.y.z>` 태그 push

### 과거 태그

`dart-v*`(0.1.0~0.2.1)와 `dart/*`(0.2.5, 0.3.0~0.3.2)는 이전 규칙의 태그입니다.
두 패키지가 한 태그 네임스페이스를 공유해 버전이 충돌했기 때문에 더 이상 사용하지 않습니다.

### 수동 배포 (CI를 쓸 수 없을 때)

```bash
cd dart/flowdux && dart pub publish
cd dart/flowdux_flutter && flutter pub publish
```

수동으로 배포했더라도 같은 커밋에 패키지별 태그를 남깁니다. 이미 게시된 버전이므로 워크플로우는 배포를 건너뜁니다.

---

## 버전 업데이트 체크리스트

### flowdux
- [ ] `dart/flowdux/pubspec.yaml` - version
- [ ] `dart/flowdux/CHANGELOG.md` - 변경사항

### flowdux_flutter
- [ ] `dart/flowdux_flutter/pubspec.yaml` - version
- [ ] `dart/flowdux_flutter/pubspec.yaml` - flowdux 의존성 버전
- [ ] `dart/flowdux_flutter/CHANGELOG.md` - 변경사항

### README.md
- [ ] Dart/Flutter 설치 버전 업데이트

---

## 참고

- pub.dev 배포 가이드: https://dart.dev/tools/pub/publishing
- 점수 확인: https://pub.dev/packages/flowdux/score
