# androidAIC v1.0 · DEV-002 Kotlin 사용 및 검증

2026-12-30 · Android `androidAIC_v1` · 기준 b6c234f · [소스](../app/src/main/java/com/leejang/sleeptandard/Potch/aic/) · [단위시험](../app/src/test/java/com/leejang/sleeptandard/Potch/aic/)

`com.leejang.sleeptandard.Potch.aic` 패키지에 Python DEV-001의 SSE.jund와 A, 알람 판단을 이식했다. 기존 DP와 서비스에 대한 변경은 없다. DEV-002는 로컬 JVM까지만 검증한다. 모델 파일은 연구 환경에 있고 APK에 포함하지 않았다. 실제 센싱, 타이머, 화면, 진동, 소리와의 연결은 DEV-003 이후 작업이다.

## 호출 계약

다음은 예약 1건과 센서 세션 1개를 가정한 예다. 호출자가 고정 모델의 바이트를 제공한다. SHA-256이 다르거나 누락되면 조기 판단을 보류한다. 입력은 저장된 CSV가 아니라 현재 `V640DpFrame`을 그대로 읽는다.

~~~kotlin
val engine = AndroidAic(AicModel.load(modelBytes))
val reservation = engine.alarm.arm(targetMs = target, nowMs = scheduledAt)

// 창 시작 전부터 새 DP 프레임마다 호출한다.
val result = engine.step(
    frame = dpFrame?.let { AicFrame.fromDp(it) },
    nowMs = executionMs,
    streamsOk = bothStreamsFresh,
    readyMs = receivedMs,
    monotonicMs = monotonicReceiptMs
)
val observation = result.observation
val request = result.request
~~~

- 예약과 스트림 상태를 한 실행 흐름에서 직렬 처리한다. `targetMs`, `nowMs`, `readyMs`는 실제 기기에서 같은 기준의 Unix ms다. `elapsedS`는 DP 세션의 상대 초, `monotonicMs`는 단조 수신 시각이다. 새 센서 세션에서만 `resetStream()`으로 이력을 초기화한다.
- 양쪽 센서의 수신 신선도는 서비스가 확인해 전달한다. 한쪽이 끊겨도 직전 DP 상태가 남을 수 있다. 수신 지연·역행·중복을 구별하고 현재 프레임을 재사용하거나 지난 경계의 알람을 소급 요청하지 않는다.
- `observation`은 420초부터 완료된 30초 경계에서 생성한다. G 또는 C 경로의 점수 순서는 W, N1, N2, N3, REM이다. 10칸 연속 유효할 때만 A의 q를 내며 처음 가능한 시각은 690초다. [T−20분,T)에서 q ≥ 0.14444355186802432를 처음 만족한 시점에 한 번 조기 요청한다.
- `step`에서 나온 요청과 센서와 무관한 정시 타이머에서 `engine.poll(nowMs)`로 받은 요청을 모두 처리한다. 실행 직전 최신 시각에 `engine.alarm.dispatch(request, nowMs) { ... }`를 호출한다. 출력 시작을 확인한 경우에만 동기적으로 true를 반환한다. 요청 전달 자체를 성공으로 처리하지 않는다. 실제 시작 전에는 OS 정시 예약을 지우지 않는다. 정시 실패 시 후속 재시도는 호출자 책임이다.
- `cancel(reservation)`은 해당 예약만 해제한다. 구예약의 지연 이벤트와 새 예약을 같은 키로 처리하지 않는다. 프로세스 종료 뒤의 상태 복원·OS 예약·preAIC와의 상호 배제는 별도 연동 대상이다.

## 동등성 재현

연구 저장소의 Python 환경과 로컬 DEV-001 모델이 필요하다. `ANDROID_AIC_REFERENCE_DIR`을 생략하면 외부 자료에 의존하는 대조 시험은 건너뛴다. 아래 명령은 기준 데이터를 만들고 자체 Gradle 캐시를 사용해 모든 앱 로컬 단위시험을 재실행한다. `PythonParityTest`가 실제 실행돼야 새 실행 ID가 일치한다.

~~~powershell
# RawdataAnalyzer 저장소 루트의 PowerShell
$env:OPENBLAS_NUM_THREADS = '1'
.\.venv\Scripts\python.exe -B -m androidAIC.dev001_check --vectors
if ($LASTEXITCODE) { throw 'DEV-001 model check failed' }
.\.venv\Scripts\python.exe -B -m androidAIC.dev002 prepare
if ($LASTEXITCODE) { throw 'Fixture preparation failed' }
$env:ANDROID_AIC_REFERENCE_DIR = (Resolve-Path 'androidAIC\outputs\DEV-002').Path
Push-Location 'C:\Coding-work\Sleeptandard_MVP_Demo'
try {
    .\gradlew.bat --offline --console=plain :app:testDebugUnitTest --rerun
    if ($LASTEXITCODE) { throw 'JVM tests failed' }
} finally { Pop-Location }
.\.venv\Scripts\python.exe -B -m androidAIC.dev002 compare
if ($LASTEXITCODE) { throw 'Parity check failed' }
~~~

결과는 연구 저장소의 `androidAIC/experiments/DEV-002_results.json`에 남는다. 자세한 실행 로그는 Android 저장소의 `app/build/reports/tests/testDebugUnitTest/index.html`에서 확인한다. 검증 범위는 동등한 DP 출력 이후의 테스트 입력이며 실제 사용자의 기상 성능 평가는 포함하지 않는다.
