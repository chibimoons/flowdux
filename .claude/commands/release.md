---
description: "Kotlin 릴리즈 — release 브랜치 생성, 버전 갱신, PR, 태그 push까지"
argument-hint: <버전>
---

# 릴리즈

Kotlin 릴리즈를 수행합니다. 인자로 버전을 받습니다: `/release 1.16.0`

> Dart 패키지(`flowdux`, `flowdux_flutter`)는 이 커맨드 대상이 아닙니다. `docs/dev/git-workflow.md`의 "릴리즈 프로세스 (Dart)"를 따르세요.

## 1. Git Workflow 규칙 로드

`docs/dev/git-workflow.md`를 Read하여 규칙을 확인하세요.

## 2. GitHub 계정 확인

```bash
gh auth status
```

`chibimoons` 계정이 Active가 아니면 `gh auth switch -u chibimoons`.

## 3. develop 브랜치에서 release 브랜치 생성

```bash
git checkout develop && git pull origin develop
git checkout -b release/<version>
```

## 4. 버전 업데이트

아래 파일들의 버전을 업데이트하세요:

- `gradle.properties` → `flowdux.version=<version>`
- `README.md` → 모든 dependency 버전
- `docs/guide/remote.md` → 모든 dependency 버전
- `docs/guide/timetravel.md` → 모든 dependency 버전
- `docs/guide/getting-started.md` → 모든 dependency 버전
- 기타 버전 참조가 있는 문서 확인: `grep -r "chibimoons:flowdux" docs/`

## 5. 커밋 & 푸시

```bash
git add <files>
git commit -m "$(cat <<'EOF'
chore: bump version to <version>

Co-Authored-By: {현재 세션의 모델명} <noreply@anthropic.com>
EOF
)"
git push -u origin release/<version>
```

## 6. PR 생성 (main 타겟)

```bash
gh pr create --base main --title "release: <version>" --body "$(cat <<'EOF'
## Summary
<이번 릴리즈에 포함된 변경 사항>

## Test plan
- [ ] 전체 모듈 테스트 통과
- [ ] 샘플 앱 컴파일 확인

🤖 Generated with [Claude Code](https://claude.com/claude-code)
EOF
)"
```

## 7. 머지 후 태그 & 배포

PR이 머지되면:

```bash
git fetch origin main --tags
git tag <version> origin/main
git push origin <version>
```

GitHub Actions(`publish-maven-central.yml`)가 자동 배포합니다 (~25분).

## 8. 배포 확인

```bash
gh run list --workflow=publish-maven-central.yml --limit 1
gh run watch <run-id>
```
