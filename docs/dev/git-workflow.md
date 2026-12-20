# Git Workflow Rules

## GitHub 계정 확인 (매번 필수)

```bash
gh auth status  # chibimoons 계정이 Active인지 확인
gh auth switch -u chibimoons  # 아니면 전환
```

## Main 브랜치 머지 규칙 (CI 강제)

`.github/workflows/protect-main.yml`이 소스 브랜치명을 검증한다.

| 허용 브랜치 패턴 | 용도 |
|-----------------|------|
| `release/*` | 릴리즈 배포 |
| `hotfix/*` | 긴급 수정 |
| `docs/*` | 문서 업데이트 |

**그 외 브랜치명(`sync/*`, `feature/*`, `fix/*` 등)은 CI에서 reject됨.**

## PR 타겟 브랜치

| 작업 유형 | 타겟 브랜치 |
|----------|------------|
| feature, fix, docs (일반) | `develop` |
| release, docs (main 직접 반영) | `main` |
| hotfix | `main` + `develop` (양쪽 모두) |

## 핫픽스 프로세스

1. `origin/main`에서 `hotfix/{short-description}` 브랜치 생성
2. 수정 → 커밋
3. `main`으로 PR 생성 → CI 통과 → 머지
4. **같은 브랜치**에서 `develop`으로도 PR 생성 → 머지
5. 필요 시 패치 태그 생성 (e.g. `1.17.1`)

```
hotfix/xxx
  ├── PR → main   (긴급 수정 반영)
  └── PR → develop (develop에도 동기화)
```

## 릴리즈 프로세스 (Kotlin)

1. `develop`에서 `release/x.x.x` 브랜치 생성
2. `gradle.properties` → `flowdux.version` 업데이트
3. `docs/guide/remote.md`, `docs/guide/timetravel.md` 버전 업데이트
4. `main`으로 PR 생성 → 머지
5. 최신 main 동기화: `git checkout main && git pull --ff-only`
6. 태그: `git tag x.x.x && git push origin x.x.x`
7. GitHub Actions 자동 배포 (~25분)

## 릴리즈 프로세스 (Dart)

`flowdux`와 `flowdux_flutter`는 버전이 서로 독립이다. **태그 하나가 패키지 하나를 배포한다.**

| 태그 | 배포 대상 |
|------|----------|
| `flowdux-v<x.y.z>` | `dart/flowdux` |
| `flowdux_flutter-v<x.y.z>` | `dart/flowdux_flutter` |

1. 해당 패키지의 `pubspec.yaml` version과 `CHANGELOG.md` 업데이트 → PR 머지
2. `./scripts/test-pubdev.sh`로 검증
3. 버전 bump가 머지된 커밋에 태그: `git tag flowdux-v<x.y.z> && git push origin flowdux-v<x.y.z>`
4. GitHub Actions(`publish-dart.yml`)가 해당 패키지만 pub.dev에 배포

- 태그 버전은 `pubspec.yaml`의 version과 같아야 한다 (다르면 CI 실패)
- 두 패키지를 함께 릴리즈하면 `flowdux` 태그를 먼저 push하고 배포 완료 후 `flowdux_flutter` 태그를 push
- `dart-v*`, `dart/*`는 과거 규칙의 태그 — 새로 만들지 말 것
- 상세: `docs/design/PUBDEV_LOCAL_TEST.md`

## 브랜치 네이밍

| 유형 | 패턴 |
|------|------|
| 기능 | `feature/{issue-number}-{short-description}` |
| 버그 수정 | `fix/{issue-number}-{short-description}` |
| 문서 | `docs/{short-description}` |
| 릴리즈 | `release/{version}` |
| 핫픽스 | `hotfix/{short-description}` |

## 커밋 메시지

```bash
git commit -m "$(cat <<'EOF'
feat(module): description

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

## Git Hooks 설정

프로젝트에 코드 품질을 강제하는 git hooks가 포함되어 있다.

### 설치 (1회)

```bash
make setup
# 또는 직접: git config core.hooksPath .githooks
```

### Hook 목록

| Hook | 시점 | 검증 내용 |
|------|------|----------|
| `pre-commit` | 커밋 전 | `.kt`/`.kts` 파일이 staged 시 `spotlessCheck` 실행 |
| `commit-msg` | 커밋 메시지 작성 후 | Conventional Commits 형식 검증 |
| `pre-push` | 푸시 전 | `detekt` + `compileKotlinJvm` 실행 |

### 유용한 명령어

```bash
make lint      # spotlessCheck + detekt
make format    # spotlessApply (자동 포맷팅)
```

### 포맷팅 실패 시

```bash
./gradlew spotlessApply   # 자동 수정
git add -u                # 수정된 파일 재스테이지
git commit                # 다시 커밋
```
