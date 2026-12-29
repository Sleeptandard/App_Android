# androidAIC v1.0 · DEV-003 앱 실시간 계산

2026-12-30 KST · androidAIC_v1 · b6c234f 기반 · [DEV-002](androidAIC_DEV-002.md) · [연산 코드](../app/src/main/java/com/leejang/sleeptandard/Potch/aic/LiveAic.kt) · [서비스](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchBleForegroundService.kt)

## 앱에서 확인하는 방법

1. 로컬 연구 모델이 포함된 debug 빌드를 사용한다. V640을 연결하고 평소처럼 알람을 설정해 활성 측정을 시작한다. 대기 화면의 신호 미리보기는 활성 측정에 해당하지 않는다.
2. Potch V640 Experiment 화면에서 **androidAIC v1.0 · 계산 전용**을 확인한다. SSE.jund 수면 단계, G 또는 호흡 대체 경로 C, 관측 경계와 연속 추정 개수가 표시된다.
3. 유효한 신호가 이어지면 측정 7분부터 30초마다 추정한다. 10번째인 11분 30초부터 각성지표 q가 표시된다. q는 모델 점수이며 사용자 개인의 기상 확률로 해석하지 않는다. 두 신호가 끊기거나 추정이 보류되면 값이 사라진다. 다시 연속 10개가 필요하다.

이 버전에서 실제 알람은 기존 preAIC와 정시 예약 경로가 처리한다. androidAIC에는 예약을 주입하지 않는다. 화면을 닫아도 기존 BLE 포그라운드 서비스가 활성 측정을 수행하는 동안 계산은 계속된다.

## 처리와 중단

- 서비스가 사용하는 PotchDataLogger는 DP가 길이와 CRC를 검증한 활성 패킷의 헤더를 파일 기록 여부와 관계없이 AicReception에 전달한다. 수신 추적에는 센서별 최근 순번, MCU 시각과 휴대폰 단조시계만 남긴다. 원신호와 기록 형식은 그대로다.
- 기존 1초 DP 틱을 한 번 호출하고 같은 잠금 안에서 전후 프레임 수를 비교한다. 새 V640 프레임과 시각만 용량 1의 채널로 보낸다. 별도 작업이 모델을 한 번 읽고 직렬 처리한다. 직전 확정 관측을 다음 경계까지 유지한다.
- 비활성 모드·BLE 종료·기록 ID 교체·분석 구간 교체·서비스 종료 시 이전 처리 결과의 발행을 차단한다. 중복 패킷은 수신 시각을 갱신하지 않는다. 빈 틱, 접촉 이탈, 연속성 단절, 누락·지연은 연속 점수를 무효화한다. 메인 스레드에서 약 1초 간격으로 확인해 마지막 처리 틱이 2초보다 오래되면 화면 잔상을 지운다.
- [공용 상태](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchServiceStateHolder.kt)의 androidAic는 별도 StateFlow다. 다른 수면 단계, 안정 점수, 기존 각성 점수와 CSV는 변경하지 않는다.

## 로컬에서 다시 빌드하기

RawdataAnalyzer 저장소를 기준으로 PowerShell에서 실행한다. 연구 모델은 Git에서 제외돼 있으므로 DEV-001 고정 파일이 있는 작업 환경을 사용한다. 해당 파일이나 포함된 APK를 공유하지 않는다.

~~~powershell
$app = 'C:\Coding-work\Sleeptandard_MVP_Demo'
.\.venv\Scripts\python.exe -B -m androidAIC.dev003_assets $app
.\.venv\Scripts\python.exe -B -m androidAIC.dev002 prepare
$env:ANDROID_AIC_REFERENCE_DIR = (Resolve-Path androidAIC/outputs/DEV-002).Path
Push-Location $app
try {
    .\gradlew.bat --offline --console=plain :app:testDebugUnitTest --rerun :app:assembleDebug
} finally {
    Pop-Location
}
.\.venv\Scripts\python.exe -B -m androidAIC.dev002 compare
~~~

앱은 assets/androidAIC_v1.0.json의 SHA-256을 검사한다. 모델이 없거나 일치하지 않으면 점수를 제공하지 않는다. 공급 경로는 app/src/debug/assets로 한정했다. release 모델 공급과 실기기 BLE·로거·알람 검증은 남아 있다.
