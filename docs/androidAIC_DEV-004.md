# DEV-004 · androidAIC v1.0 스마트 알람 전환

2026-12-30 KST · androidAIC_v1 · 기준 b6c234f · [계산과 로컬 모델 공급](androidAIC_DEV-003.md) · [판단](../app/src/main/java/com/leejang/sleeptandard/ClassFile/PotchAlarmTriggerPolicy.kt) · [출력](../app/src/main/java/com/leejang/sleeptandard/ClassFile/AlarmReceiver.kt)

## 앱 동작

- 새 알람을 설정하면 정시 예약을 먼저 등록한다. 성공한 예약만 활성화하고 이전 예약을 정리한다. 같은 시각으로 변경해도 새 식별자를 쓴다. 정시 등록에 실패하면 이전 예약을 덮어쓰지 않는다.
- V640 활성 측정에서는 7분부터 30초마다 SSE.jund 단계를 추정한다. 유효한 10칸이 이어진 뒤 11분 30초부터 점수 q를 계산한다. 실험 화면에서 단계, 경로, 시점, q를 볼 수 있다. preAIC 100점 척도는 진단용으로 유지한다.
- 설정 시각이 07시라면 06시 40분부터 07시 직전까지 새로 나온 q가 0.14444355186802432 이상인 첫 관측으로 조기 출력을 시도한다. 화면의 역치 표시는 반올림하며 계산에는 고정 파일의 Double 값을 쓴다. 기록이 오래된 경우와 2초를 초과한 입력·처리 지연은 제외한다.
- 조기 음원 준비는 IO 작업으로 실행하며 출력 직전에 예약, 관측, BLE, 시계를 재검사한다. 소리 재생 시작 또는 진동 장치의 요청 성공이 확인되면 해당 정시 예약을 해제한다. 두 출력 모두 실패하면 재시도 없이 정시에 다시 처리한다. 둘 다 끈 사용자에게는 정시 알림만 안내한다.
- 기존 설치에서 식별자가 없는 예약은 정시 경로로만 처리한다. 새 판단을 쓰려면 해당 버전에서 예약한다. 모델 파일이 없는 빌드도 정시 경로만 사용한다. DEV-003의 계산 전용 설명과 기존 preAIC 발화 설명은 DEV-004부터 변경됐다.

## 검증

[DEV-003 재현 절차](androidAIC_DEV-003.md)의 prepare와 모델 공급을 완료하고 Gradle에 `:app:assembleDebugAndroidTest`를 추가한다. 전체 JVM 129건과 Android 12 임시 에뮬레이터 계측 8건이 통과했다. 대상은 `ClassFile.AlarmReservationTest` 5건, `ClassFile.DeadlineDeliveryTest` 2건, `Potch.PotchLogLifecycleTest#notificationSaveStopsServiceAndStaleRequestsCannotPostItAgain` 1건이다.

계측 시험 두 건은 별도 오프라인 에뮬레이터에서만 `-e dev004Sandbox true`로 실행한다. 시험이 실제 AlarmManager에 단기 예약을 걸고 시스템 진동 API 및 알림을 호출하므로 사용자 기기에서는 실행하지 않는다. 실제 팟치 신호, 실물 진동, 사용자의 청취 여부, 재부팅 후 복구와 제조사별 백그라운드 제한은 검증하지 않았다.

모델은 Git 제외 로컬 debug 자산이다. 앱과 시험 APK를 외부로 배포하지 않는다. 기존 preAIC 특징과 CSV 열은 유지하고 새 발화 이벤트에는 이전 점수와 역치를 쓰지 않는다. 정시 이벤트의 모델 ID는 해당 예약의 판단 정책을 뜻한다. 모델이 실제 실행됐는지는 이 ID 하나로 판단할 수 없다.
