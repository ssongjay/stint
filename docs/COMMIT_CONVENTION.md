# Commit Convention

기존 `buy-good-things`, `popwords`, `news-risk-monitor`의 최신 커밋 규칙에 맞춘다.
이 문서를 Stint 커밋 메시지의 기준으로 사용한다.

## 제목

```text
type: 대상 + 변화
```

- 한국어를 기본으로 쓰고 코드 식별자와 기술 용어는 영어를 유지한다.
- scope와 agent 태그를 기본 형식으로 넣지 않는다.
- 짧은 제목에 핵심 대상과 변화 또는 목적을 드러낸다.
- `~한다` 어미는 강제하지 않는다.
- 타입은 `feat`, `fix`, `docs`, `refactor`, `test`, `chore`, `perf`, `ops` 등을 쓴다.
- 배포·서비스·운영 설정은 `ops`로 분류한다.

## 본문과 Lore trailer

본문은 변경 이유부터 설명한다. diff에 이미 드러나는 파일 목록을 반복하기보다
선택한 경계, 제약과 검증 범위를 남긴다. 본문 다음에 빈 줄 하나를 두고
필요한 trailer를 연속된 블록으로 쓴다. trailer 사이에는 빈 줄을 넣지 않는다.

```text
fix: 재연결 후에도 최신 타이머 상태 유지

늦게 도착한 이전 응답이 새 상태를 덮어 남은 시간이 되돌아갈 수 있어
연결 identity와 revision을 함께 확인하도록 했다.

Constraint: 오프라인 캐시를 다른 서버의 데이터와 섞지 않는다
Confidence: high
Scope-risk: narrow
Directive: 설정 전환과 스냅샷 저장은 같은 경계에서 처리한다
Tested: 지연 응답과 재연결 회귀 테스트
Not-tested: 실제 기기의 장시간 절전
```

검토한 대안이 있으면 `Rejected: 대안 | 이유`를 추가한다. 실제로 실행한
검증만 `Tested`에 적고 확인하지 못한 범위는 `Not-tested`로 구분한다.

```sh
git show -s --format=%B HEAD | git interpret-trailers --parse
```

## 커밋 경계

- 하나의 의사결정 또는 되돌릴 수 있는 논리 단위로 나눈다.
- 관련 파일만 명시적으로 stage한다.
- 연결 키, DB 비밀번호, 개인 설정, 캐시, 백업, 설치 파일을 커밋하지 않는다.
- 커밋을 만들면 해당 브랜치를 원격에 push하고 반영 여부를 확인한다.
