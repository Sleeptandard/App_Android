# Android DP 피처·각성점수 로그

| 항목 | 저장 방식 |
| --- | --- |
| 파일명 | `DP feature and score_YYMMDD_HHMMSS.csv` |
| 파일명 예시 | `DP feature and score_261201_235213.csv` |
| 파일명 시각 | 알람을 처음 설정한 휴대폰의 현지 시각 |
| 저장 위치 | 기록 종료 후 `Download/PotchLogs` |
| 행 단위 | Potch 640 Active 모드에서 생성된 DP 프레임당 한 행 |

## 저장하는 피처

| 구분 | CSV에 저장되는 값 |
| --- | --- |
| 시각 | 프레임 계산 시점의 휴대폰 시각 `timestamp` (Unix 밀리초) |
| ECG 심박수 | 30초 HR, 10초 HR (bpm), 10초 HR Burst (%) |
| ECG 심박변이도 | RMSSD (30초·180초), SDNN (180초), LF/HF 비율 (180초) |
| 호흡 | 60초 RR (분당 호흡수), 180초 RRV (RMSSD·SDBB, ms), 60초 스펙트럼 엔트로피, Sigh Burst 비율 |
| PPG 및 ECG–PPG | 맥파 진폭 감소율 (PWAD, %), 20초 펄스 전달 시간 (PTT, ms) |
| IMU | 움직임 크기 (1초·10초·30초, mg), 자세 기울기 변화 (°) |
| IMU 미세움직임 | 0.5–5 Hz 분산 (g²), 축별 최대 변화량 (g), 0.05 g 이상 감지 여부 |
| DP 신호 품질 | ECG·PPG·호흡의 신호 품질 지수 (SQI) |
| DP 3분 추세 | HR 변화량 (bpm), RR 변화량 (분당 호흡수) |
| 각성점수 | 미세움직임, HR, HRV, RR, RRV, 최종 각성점수 |

PPG 3채널 Lower-Envelope RR·RRV는 현재 CSV에 열만 있고 값은 비워 둡니다.

## 세션 이벤트 CSV

`potch640_events_*.csv` 또는 기기 형식이 정해지기 전에는 `potch_events_*.csv`에 알람·연결·센서 이벤트와 상태를 기록합니다. 평상시 스냅샷은 약 10초 간격이며, 기상 윈도우·알람 울림·추가 센싱 중에는 약 1초 간격입니다. 원시 파일의 실제 이름은 `RAW_STARTED` 행에 기록됩니다. `model_id`는 `android_pre_aic`이며, `aic_score`에는 Android 최종 각성점수를 기록합니다.
