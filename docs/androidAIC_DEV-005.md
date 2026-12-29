# androidAIC_v1_log.csv 사용 및 분석 안내

## 수면 테스트 후 파일 꺼내기

1. 로그 기능이 포함된 앱에서 새 알람을 예약한다. 별도의 기록 시작 버튼은 없다. 취소하거나 같은 시간에 다시 예약해도 이전 파일이 보존된다.
2. 기상 후 알람을 해제한다. 앱의 **팟치 → androidAIC 로그**에서 새로고침하고 정시와 수정 시각으로 해당 밤을 찾는다. 실험 화면의 동일 섹션에서도 접근할 수 있다.
3. **저장**을 눌러 기기의 원하는 위치를 선택한다. 기본 파일명은 `androidAIC_v1_log.csv`다. 여러 밤을 함께 보관할 때는 날짜별 폴더를 사용하거나 저장 시 이름을 바꾼다.
4. 저장한 사본을 확인한 후 필요하면 앱에서 종료 파일을 삭제한다. 활성 상태의 파일도 내보낼 수 있지만 이후 행은 사본에 반영되지 않는다. 앱 삭제·저장공간 초기화 전에 내보낸다.

앱 전용 백업 제외 영역의 예약별 폴더에 UTF-8 CSV를 쓴다. 기존 Potch ZIP·CSV·자동 전송에 포함하지 않는다. 파일에는 수면 단계 추정값과 절대 시각이 있으므로 저장 위치와 공유 범위에 유의한다.

## 먼저 확인할 항목

- `OUTPUT` 행에서 `reason=EARLY`면 조기 출력, `DEADLINE`이면 정시 출력이다. `audio_started_ms`와 `vibration_requested_ms` 중 존재하는 가장 이른 시각을 출력 시작 근거로 사용한다. 소리 재생 확인과 진동 API 요청 성공을 뜻한다. 실제 청취나 기상 시각은 알 수 없다.
- 두 칸이 비어 있으면 해당 시도에서 소리·진동 성공을 확인하지 못했다. 정시에는 이 경우에도 울림 화면과 알림을 요청한다. `RING_STATE`는 앱 상태 확정, `NOTIFICATION_REQUESTED`는 알림 게시 호출이다. 두 사건을 소리 재생으로 세지 않는다.
- `target_ms`에서 위 출력 시각을 빼고 60,000으로 나누면 정시보다 몇 분 일찍 출력했는지 알 수 있다. `DISMISSED`의 `at_ms`에서 출력 시각을 빼면 해제까지의 경과시간이다. 해제 기록이 없으면 미확인이다.
- `OBSERVATION`만 골라 30초 점수 추이를 본다. 동일한 관측값이 `DECISION`에도 실릴 수 있다. 같은 `ready_ms`와 `boundary_s`로 연결한다. 연결 재시작 후 경계초가 다시 작아질 수 있어 경계초만으로 합치지 않는다.
- `DECISION` 중 `EARLY_REQUEST` 행이 실제 요청이다. `met_threshold=true`만으로 요청이나 출력이 있었다고 판단하지 않는다. `DEADLINE_RECEIVED`는 조기 시도 유무를 구분한다. 정확한 원인은 앞선 STREAM·OBSERVATION·DECISION과 OUTPUT을 함께 본다.

## 열 설명

| CSV 열 | 의미 |
|---|---|
| schema, model, event, reason | 형식 버전 1, 예약 정책, 사건과 사유 코드 |
| local_time, at_ms, monotonic_ms | 오프셋 포함 현지 시각, Unix 밀리초, 휴대폰 부팅 이후 단조시계 밀리초 |
| armed_ms, target_ms, window_start_ms | 설정 시각, 정시 T, T−20분 |
| relative_ms, in_window | at_ms−T. 음수면 정시 전. 사건 시각이 [T−20분, T)에 포함되는지 표시 |
| boundary_s, elapsed_s, ready_ms, processing_ms | 30초 경계, DP 경과초, 프레임 처리 기준 시각, 틱 이후 기록까지 단조시계 지연 |
| status, route, consecutive, stage | 추정 상태, G 또는 호흡 대체 경로 C, 연속 유효 칸 수, 최대 점수 단계 |
| score_w, score_n1, score_n2, score_n3, score_rem | SSE.jund의 다섯 단계 점수 |
| q, theta, met_threshold | 모델 A 출력, 고정 역치, q ≥ θ 여부. 반올림 전 값으로 비교 |
| audio_started, vibration_requested | 해당 출력에서 소리 재생을 확인했는지, 진동 장치로 요청을 보냈는지 |
| audio_started_ms, vibration_requested_ms | 각각의 성공 확인 시각. 실패·미사용 시 빈칸 |

숫자가 없는 칸은 결측 또는 해당 없음이다. 엑셀에서 긴 숫자를 표시할 때는 원본을 보존한다. 시계 변경 시 파일의 행 순서와 monotonic_ms도 함께 확인한다.

## 주요 사건

| 사건 | 해석 |
|---|---|
| SCHEDULED, REPLACED, CANCELLED | 설정과 출력 옵션, 교체, 취소 |
| MONITOR_STARTED, MONITOR_FAILED | 창 감시 시작 시 상태 또는 감시 시작 실패 |
| STREAM | 활성 신호 준비·중단·모델 부재·초기화 상태 전환. 초당 반복 기록하지 않는다 |
| OBSERVATION | WARMING은 10칸 준비, INTERRUPTED는 연속성 부족, ABSTAIN은 추정 보류, READY는 유효 q |
| DECISION | BEFORE_WINDOW, BELOW_THRESHOLD, OUTPUT_DISABLED, MONITOR_NOT_ACTIVE, STALE 등은 미선택 사유. EARLY_REQUEST는 요청, EARLY_NOT_COMPLETED와 EARLY_ERROR는 미완료 |
| DEADLINE_RECEIVED | NO_EARLY_REQUEST 또는 EARLY_INCOMPLETE. 요청 소진 표시를 기준으로 구분한다 |
| OUTPUT, RING_STATE, RING_NOT_COMMITTED | 출력 결과, 앱 울림 상태 저장, 저장 실패 등으로 정지 |
| NOTIFICATION_REQUESTED, NOTIFICATION_FAILED, DISMISSED | 알림 요청, 게시 오류, 사용자 해제 |

모델이 없거나 신호가 끊기면 30초 관측 자체가 없을 수 있다. 파일 쓰기는 알람과 별도로 진행되어 강제 종료·저장공간 부족 때 끝부분이 누락될 수 있다. 진행 중 파일의 마지막 불완전한 줄은 내보내기에서 제외하고 다음 기록 시 복구한다.
