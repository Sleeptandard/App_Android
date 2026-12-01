# 640 Updates

Android 앱의 Potch V640 전환 변경사항. 패킷과 원시 로그 형식은 `POTCH_V640_PROTOCOL_AND_LOGGING.md`를, 1초 단위 데이터 처리는 iOS `SwiftDPProcessor`와 `ChunkAssembler1s`를 기준으로 구현했다.

## BLE 연결과 패킷 파싱

- `Potch Dev`와 `Potch640` 이름을 V640으로 식별한다. ATT MTU 247을 요청하며, 기존 Active 패킷은 MTU 193 이상, 자이로 포함 Active 패킷은 MTU 241 이상에서 수신할 수 있다. [PotchBleManager.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchBleManager.kt)
- 사용자가 연결을 요청하면 즉시 연결을 시도한다. 등록된 팟치의 연결이 끊기면 Android `autoConnect`에 등록해 팟치가 다시 연결 가능한 상태가 될 때까지 대기한다. 연결이 성립한 뒤에는 서비스 탐색과 알림 구독의 기존 시간 제한을 적용한다. 직접 연결을 해제하거나 대기 중 등록을 제거하면 자동 연결 요청을 취소한다. [PotchBleManager.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchBleManager.kt)
- 알림 구독 후 현재 화면과 수면 측정 상태에 맞춰 센서 모드를 설정한다. 수면 측정 중에는 화면과 앱 상태에 관계없이 Active(`0x20`)를 사용한다. 평소에는 포그라운드의 HomeScreen, PotchScreen, ExperimentScreen에서 Ready 스트리밍(`0x11`)을 사용하고, 다른 화면으로 이동하거나 앱이 백그라운드로 가면 Ready 스트리밍을 중지한다(`0x12`). 수면 측정이 끝나고 연결이 유지되면 Active를 중지한 뒤(`0x21`) 현재 화면의 모드로 전환한다. [PotchV640SensorMode.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchV640SensorMode.kt)
- 길이·헤더·CRC-16/CCITT-FALSE를 확인한다. PPG의 Green·Red·IR은 각각 19비트로 분리하고, ECG·호흡은 signed 24비트 big-endian으로 읽는다. ADS1292R 상태에서 RLD·RA·LA 전극 탈착을 읽고 배터리 충전 비트를 ADC 값과 분리한다. [PotchV640Packet.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchV640Packet.kt)

| 모드 | 스트림 | 헤더 | 패킷 크기 | 패킷당 샘플 |
| --- | --- | --- | ---: | --- |
| Ready | PPG·IMU | `A5 5B` | 54 B | PPG 4세트, IMU 2개 |
| Active | PPG·IMU | `A5 5A` | 190 B | PPG 16세트, IMU 8개 |
| Ready | PPG·IMU·자이로 | `A5 5D` | 66 B | PPG 4세트, 가속도와 자이로 각 2개 |
| Active | PPG·IMU·자이로 | `A5 5C` | 238 B | PPG 16세트, 가속도와 자이로 각 8개 |
| Ready | ECG·임피던스 호흡 | `A5 6F` | 163 B | CH2 ECG와 CH1 호흡 각 25개 |
| Active | ECG·임피던스 호흡 | `A5 6E` | 163 B | CH2 ECG와 CH1 호흡 각 25개 |

## 데이터 처리와 각성지표

- Active ECG·호흡 250 Hz, PPG 128 Hz, IMU 64 Hz를 공통 MCU 타임스탬프로 맞추고, Android 포그라운드 서비스에서 1초마다 처리한다. 두 스트림의 시퀀스와 연속성은 각각 추적한다. 3축 가속도는 1,024 LSB/g로 환산한다. [V640DataProcessor.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/V640DataProcessor.kt) · [PotchBleForegroundService.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchBleForegroundService.kt)
- 자이로 포함 패킷은 iOS와 동일하게 PPG 뒤, CRC 앞에서 3축 자이로를 signed 16비트 little-endian으로 읽는다. DP와 실험장의 움직임 요약은 3축 가속도를 사용한다. [PotchV640Packet.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchV640Packet.kt) · [ExperimentScreen.kt](../app/src/main/java/com/leejang/sleeptandard/Screen/ExperimentScreen.kt)
- iOS `DPFrame`의 44개 필드에 대응하는 Kotlin 출력을 추가했다. ECG 박동 검출, HRV 시간·주파수 지표, 호흡수·호흡변이도, 움직임, PPG PI·PWAD·PTT를 계산한다. DP와 화면에서 표시하는 심박에는 Green PPG 보조값이 포함될 수 있다. [V640DataProcessor.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/V640DataProcessor.kt)
- 각성 계산의 HR·HRV에는 CH2 ECG 박동 간격을 입력한다. RR에는 CH1 임피던스와 ECG 유래 호흡을 결합한 호흡수를, RRV에는 CH1 임피던스에서 검출한 호흡 간격을 입력한다. 각성 계산은 ECG·호흡 입력과 기존 Android 점수식 및 임계값을 사용한다. [PotchDataProcessor.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchDataProcessor.kt) · [PotchArousalCalculator.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchArousalCalculator.kt)

## 원시 로그

- V640 알람 세션의 첫 유효 Active 패킷에서 `potch640_raw_*.bin`을 생성한다. PPG·IMU와 ECG·호흡 원본을 수신 순서대로 같은 파일에 기록한다. 파일은 8바이트 헤더 `P640` + 버전 1 + 예약 바이트 3개로 시작한다. 각 레코드는 휴대폰 수신 시각 8바이트(Unix ms LE), 페이로드 길이 2바이트(LE), 원본 패킷 190·238·163바이트 중 하나로 구성된다. [PotchV640RawLog.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchV640RawLog.kt)
- 원시 기록은 알람 해제 후 5분까지 이어진다. 앱 재시작 시 같은 알람 파일의 완전한 레코드를 유지하고 잘린 마지막 레코드를 제거한 뒤 이어 쓴다. V640 로그는 로컬로 내보내며, 서버 업로드 계약은 기존 142바이트 패킷 형식에 적용된다. 한 알람에서 두 기기 형식이 수신되면 형식별 파일을 생성한다. [PotchDataLogger.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchDataLogger.kt) · [AlarmLogSession.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/AlarmLogSession.kt) · [기존 업로드 계약](potch-raw-upload-api.md)
- DP feature CSV는 기존 수면 세션이 준비된 뒤 원시 기록과 같은 구간에서 V640 DP 프레임을 1초 틱마다 한 행으로 저장한다. `DP feature_YYMMDD_HHMMSS.csv`의 시각은 알람을 설정한 휴대폰 시각이고, `timestamp` 열은 프레임 계산 시점의 휴대폰 Unix 밀리초다. 파일명 충돌 시 번호를 붙인다. 종료 시 `Download/PotchLogs`에 내보내며 재시작 시 마지막 불완전한 행을 복구한다. [PotchDpFeatureLog.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchDpFeatureLog.kt)
- ECG HR 열은 ECG에서 계산된 값만 저장한다. 30초 HR은 iOS DP와 동일한 NN 간격 중앙값 기반 BPM을 사용한다. 호흡 burst 열은 DP의 진폭 비율(`respAmpBurst`)을 저장한다. 3채널 PPG lower-envelope RR·RRV는 참조한 DP에 정의가 없어 빈 열을 남긴다. NaN이나 무한대는 빈 셀로 저장한다. [PotchDpFeatureLog.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchDpFeatureLog.kt)
- BLE 디버그는 `potch_debug_log_*.txt`에, 안정 구간과 기준선 정보는 `potch_stability_episode_log_*.csv`에 기록한다. [PotchDataLogger.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchDataLogger.kt)

## 개인 기준선

- V640의 기준선과 학습 후보는 `potch_v640_stability.db`에 저장한다. HR·HRV는 ECG 박동에서, RR·RRV는 ADS1292R 호흡 신호에서 얻은 값으로 새로 학습한다. 구형 Potch는 `potch_stability.db`를 사용한다. [StableCandidateTable.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/StableCandidateTable.kt) · [PotchStabilitySessions.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchStabilitySessions.kt)
- 측정 경로가 선택되면 해당 저장소의 기준선을 불러와 세션 동안 사용한다. V640의 유효 후보가 충분히 쌓이면 세션 종료 시 기준선을 갱신하고, 이후 세션에 적용한다. [PotchStabilityCalculator.kt](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchStabilityCalculator.kt)

## ExperimentScreen

V640은 DP에서 필터링한 실제 파형을 표시한다. 전극 탈착 상태에서는 화면에 상태를 표시한다. [ExperimentScreen.kt](../app/src/main/java/com/leejang/sleeptandard/Screen/ExperimentScreen.kt)

| 파형 | 전처리 | 표시 범위 |
| --- | --- | --- |
| ECG CH2 | QRS 대역 5–25 Hz, 250 Hz | 최근 최대 8초 |
| 임피던스 호흡 CH1 | 호흡 대역 0.08–0.45 Hz, 10 Hz로 다운샘플링 후 필터링 | 최근 최대 30초 |

## 검증과 후속 확인

- Android 단위 테스트 53개와 에뮬레이터 테스트 11개가 통과했다. 합성 신호를 사용해 이중 스트림 파싱, ECG·호흡 지표 입력, PPG 보조 심박과 각성 입력의 분리, 파형 버퍼, P640 파일 복구, V640 기준선의 독립 학습을 확인했다. [V640 처리 테스트](../app/src/test/java/com/leejang/sleeptandard/Potch/PotchV640ProcessorTest.kt) · [원시 로그 테스트](../app/src/test/java/com/leejang/sleeptandard/Potch/PotchV640RawLogTest.kt) · [기준선 테스트](../app/src/androidTest/java/com/leejang/sleeptandard/Potch/PotchBaselineSourceTest.kt)
- 실기기 BLE 수신과 착용 중 파형 표시, 동일 원시 파일을 재생했을 때 iOS·Android DP 출력값의 일치는 추가 확인이 필요하다. V640에는 외부 NTC가 없어 피부온도 데이터가 제공되지 않는다.
