# 데이터와 동기화 모델

정의의 기준은 shared/src/commonMain/kotlin/dev/stint/shared/Models.kt와
server/src/main/kotlin/dev/stint/server/Database.kt다.

| 테이블 | 내용 |
|---|---|
| subjects | 주제와 집중·휴식 설정, 보관 여부 |
| app_state | 단일 사용자 현재 revision |
| timer_state | 단일 활성 타이머, 누적 milliseconds, 실행 기준 시각, 현재 단계와 긴 휴식 사이클 |
| focus_sessions | 완료한 집중 기록과 회고. PK는 원본 집중 timer id |
| processed_commands | 이미 적용한 command id |
| devices | 기기 이름과 최근 연결 시각 |
| recent_memos | 최근 저장 회고의 SHA-256·본문·사용 revision. 중복 없이 최대 5개 |
| plan_state | 계획 revision과 전 기기에 적용되는 기본 사이클 |
| hour_plans | 날짜·시각으로 구분한 한 시간 제목, 사이클 유형과 각 회차의 공부 분 |
| journal_state | 관찰 기록과 표시 순서의 revision |
| journal_observations | 현지 날짜, 10분 구간 시작 분, 본문, 서버 작성 시각 |
| journal_orders | 순서를 바꾼 날짜·구간에 속한 항목 ID 목록 |

## 변경 처리

state 행을 잠근 뒤 receipt를 먼저 확인한다. 신규 명령일 때만 expectedRevision을
비교한다. 상태·기록·receipt·revision을 한 트랜잭션에서 확정한 뒤 알림을 보낸다.
기기 presence는 domain revision을 올리지 않는다. 조회는 일관된 snapshot을 사용한다.

focus 타이머가 만료되면 정확한 deadline으로 기록을 한 번 만든다. 휴식은 집중
통계에 넣지 않는다. 수동 종료는 실제 집중 초만 기록하며 1초 미만은 만들지 않는다.
동일 timer id의 기록은 PK에서도 중복되지 않는다. 타이머는 매초 저장하지 않는다.

회고를 저장할 때 최근 문구 이력도 같은 트랜잭션에서 갱신한다. 앞뒤 공백을
제거한 본문의 UTF-8 SHA-256으로 중복을 구분하고 마지막 저장 revision 순서로
최근 5개를 유지한다. 오래된 집중 기록을 수정해도 실제 저장 순서가 반영된다.
빈 회고는 추천에 추가하지 않으며 명령 재전송은 이력 순서를 다시 바꾸지 않는다.
기존 DB는 최초 이관 때 기록 종료 시각순으로 최대 5개를 가져온다.

주제의 `pomodoroEnabled`와 `autoStartBreak`는 서버에 저장되는 동기화 설정이다.
둘 다 기본값은 true이며 기존 DB에는 누락된 컬럼만 추가한다. 새 클라이언트는
`SaveSubjectRequest.includesFlowSettings=true`로 두 설정의 저장 의도를 표시한다.
이 필드가 없는 구버전 요청은 기존 주제를 편집해도 저장된 흐름 설정을 유지한다.

주제의 `longBreakEnabled` 기본값은 false다. 새 클라이언트는
`SaveSubjectRequest.includesLongBreakSetting=true`로 긴 휴식 옵션을 저장한다.
사이클은 타이머의 현재 주제와 기기 시간대 기준 날짜에 연결된다. 주제나 날짜가
바뀐 뒤 처음 시작하거나, 완료한 사이클 다음에 시작하면 사이클 횟수를 처음부터
센다. `RESET_CYCLE`은 대기 상태에서 현재 사이클의 횟수를 초기화한다. 기존
집중 세션과 타이머의 누적 완료 횟수는 이 카운터와 별개다.

클라이언트는 같은 연결 identity에서 낮은 revision을 폐기한다. 서버 연결 변경과
accepted snapshot 저장은 같은 mutex에서 처리해 이전 서버 응답이 새 서버 캐시를
오염시키지 못하게 한다. UTC epoch milliseconds를 보관하고 표시·날짜 집계는
현재 기기의 현지 시간대를 사용한다.

## 계획

계획 날짜는 기기 현지 달력으로 선택한 `YYYY-MM-DD`이며, 같은 날짜를 선택한
맥과 Android에서 같은 계획을 본다. 각 날짜의 0시부터 23시까지 한 시간에 계획
하나를 저장한다. 기본 사이클은 공부 15분·휴식 5분을 3회 또는 공부 25분·휴식
5분을 2회 반복한다. 회차별 공부 분만 저장하고 휴식은 회차의 전체 길이에서
공부 분을 뺀 값이다. 기본 사이클 변경은 새 시간의 초기값에 적용한다.

기존 스냅샷과 WebSocket에는 계획 revision을 싣는다. 계획 화면이 열린 기기는
이 값이 올라가면 보고 있는 날짜의 계획을 다시 조회한다. 개별 날짜의 계획은
`GET /v1/plans/{date}`로 읽고, 시간과 기본 사이클은 각각 `PUT /v1/plans/{date}/hours/{hour}`,
`PUT /v1/plans/default`로 저장한다. 저장 요청은 읽을 때의 계획 revision과
명령 ID를 보낸다. 먼저 저장한 변경이 있으면 충돌을 반환하고, 재전송된 명령은
한 번만 적용한다. 기존 DB에는 계획 테이블을 추가한다.

## 기록

`GET /v1/journal/{date}?zone={zone}`에서 관찰, 지정한 표시 순서, 현지 날짜에
시작한 집중 세션과 회고를 조회한다. 관찰의 구간은 하루 중 10분 단위 시작 분으로
저장하고 작성 시각은 epoch milliseconds로 보관한다. 구간 내 표시 순서는 관찰
ID와 세션 ID를 함께 참조한다. 기록 수정과 순서 변경은 같은 경로에 PUT으로 보내며
별도 기록 revision과 명령 ID로 충돌 및 재전송을 처리한다. WebSocket 스냅샷은
기록 revision을 보내고, 기록 화면이 열려 있으면 선택한 날짜를 다시 조회한다.

## 비밀과 캐시

개인 연결 키는 JSON 직렬화 대상이 아니다. macOS Keychain, Android Keystore로
보호한다. 서버별 identity hash로 캐시를 구분하고 원자적인 파일 교체로 저장한다.
Android cloud backup/device transfer에서는 설정·캐시를 제외한다.

서버는 MySQL을 원본으로 삼고 앱 캐시는 백업을 대신하지 않는다. DB 백업은
연결 키와 분리해 암호화하고, 별도 환경에 복원 검증한 뒤 운영 절차로 사용한다.
