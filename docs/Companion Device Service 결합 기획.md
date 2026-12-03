# Companion Device Service 결합 기획

수면 측정 중 앱 프로세스가 종료되거나 BLE 재연결 대기가 길어졌을 때, Android의 팟치 근접 감지를 복구 계기로 사용한다. 평소 재연결은 기존 `autoConnect`가 담당한다. Android가 등록된 팟치를 감지하면 `CompanionDeviceService`를 백그라운드에서 실행할 수 있다. 감지 이벤트를 받은 앱은 진행 중인 수면을 확인하고 기존 포그라운드 서비스를 통해 BLE 연결과 저장을 재개한다. [Android BLE 백그라운드 가이드](https://developer.android.com/develop/connectivity/bluetooth/ble/background)

## 현재 코드에 연결할 지점

| 구성 요소 | 현재 동작과 결합 방향 |
| --- | --- |
| [PotchScreen](../app/src/main/java/com/leejang/sleeptandard/Screen/PotchScreen.kt) | 처음 팟치를 선택하면 같은 등록 흐름에서 Android 동반 기기 승인 화면을 연다. 이전 버전에서 앱에만 등록된 팟치도 팟치 스크린에서 다음에 기기를 선택할 때 승인할 수 있다. |
| [AndroidManifest.xml](../app/src/main/AndroidManifest.xml) · `PotchCompanionDeviceService` | 동반 기기 기능을 선택 사항으로 선언하고, `REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE`와 `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND`를 추가한다. 새 서비스는 `android.companion.CompanionDeviceService` 인텐트와 `BIND_COMPANION_DEVICE_SERVICE`로 시스템 바인딩을 받는다. 감지 콜백은 복구 요청을 전달한다. |
| [PotchBleForegroundService](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchBleForegroundService.kt) | `START_STICKY`, 기기 감지 콜백, 기상 윈도우 시작에서 공통 복구 검사를 호출하도록 한다. 현재 기상 윈도우 시작 경로는 각성점수 모니터링을 시작한다. 유효한 수면 세션과 등록 팟치가 있고 BLE 수신기가 없을 때 이 경로에서도 센싱 복구를 요청한다. |
| [PotchBleManager](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchBleManager.kt) | `connectToAddress()`와 GATT 구독 흐름을 사용한다. 장기 대기 중 팟치가 다시 확인되면 기존 GATT를 닫고 `autoConnect=true`로 재등록하는 경로를 추가한다. |
| [AlarmLogSessionStore](../app/src/main/java/com/leejang/sleeptandard/Potch/AlarmLogSessionStore.kt) · [PotchDataLogger](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchDataLogger.kt) | 저장된 수면 세션 ID와 revision으로 복구 가능 여부를 확인한다. 재연결 후 첫 패킷부터 기존 세션의 원시 BIN과 DP·각성점수 CSV에 이어 쓴다. 수신이 끊긴 시간은 파일의 타임스탬프 공백으로 남고, 재연결 뒤 DP 분석 버퍼를 다시 쌓는다. |

백그라운드에서 포그라운드 서비스를 시작하는 경로는 동반 기기 앱에 허용되는 권한과 현재 BLE 권한을 확인한다. 복구 시 앱 화면을 열지 않고 센싱 상태를 서비스 알림에 표시한다. [서비스 시작 조건](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start#exemptions) · [CompanionDeviceService 선언](https://developer.android.com/reference/android/companion/CompanionDeviceService#SERVICE_INTERFACE)

## 1. 팟치 등록과 감지 시작

```mermaid
flowchart TD
    A["PotchScreen에서 팟치 선택"] --> B{"이 팟치의 동반 기기 승인이 필요한가?"}
    B -->|필요| C["팟치 검색을 잠시 멈추고 Android 승인 화면 열기"]
    B -->|이미 승인 또는 미지원| E["선택한 팟치에 BLE 연결"]
    C -->|승인| D["선택한 주소를 확인하고 동반 기기 등록"]
    D --> E
    C -->|취소 또는 실패| E
    E --> F["센서 알림 구독 성공 후 앱에 팟치 등록"]
    F --> G["수면 알람 설정"]
    G --> H["동반 기기 승인이 있으면 Android 근접 감지 등록"]
    G --> I["포그라운드 서비스로 센싱 시작"]
```

- 선택한 팟치가 아직 광고 중일 때 Android 동반 기기 승인을 먼저 요청한다. Android 검색 필터와 승인된 기기 확인에 사용자가 선택한 주소를 사용한다. 승인·취소 결과를 받은 뒤 기존 BLE 연결을 진행하고, 알림 구독이 준비되면 앱에 팟치 주소를 저장한다. 이미 동반 기기로 승인한 팟치는 이후 바로 BLE에 연결한다. [팟치 등록 코드](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchBleViewModel.kt) · [동반 기기 등록 가이드](https://developer.android.com/develop/connectivity/bluetooth/companion-device-pairing)
- 앱의 최소 지원 버전은 API 26이다. **API 26–30**은 기존 BLE 흐름을 사용한다. **API 31–35**는 등록된 동반 기기의 주소로 감지를 신청하고 `onDeviceAppeared`를 받는다. **API 36 이상**은 association ID로 감지를 신청하고 `onDevicePresenceEvent`를 받는다. 두 콜백은 동일한 앱 내부 복구 경로로 전달한다. 시스템 기능 미지원과 사용자 승인 취소도 기존 BLE 경로로 처리한다. [앱 빌드 설정](../app/build.gradle.kts) · [주소 기반 감지](https://developer.android.com/reference/android/companion/CompanionDeviceManager#startObservingDevicePresence(java.lang.String)) · [association ID 기반 감지](https://developer.android.com/reference/android/companion/ObservingDevicePresenceRequest.Builder#setAssociationId(int))

## 2. 앱이 살아 있고 BLE가 끊긴 경우

```mermaid
flowchart TD
    A["수면 중 BLE 끊김"] --> B["기존 autoConnect로 재연결 대기"]
    B --> C{"GATT 구독과 패킷 수신이 복구됐나?"}
    C -->|예| G["같은 수면 세션에 기록 재개"]
    C -->|계속 대기| D{"장기 대기 기준 경과 후 팟치가 확인됐나?"}
    D -->|대기 유지| B
    D -->|예| E{"세션이 유효하고 여전히 재연결 대기 중인가?"}
    E -->|예| F["기존 GATT close 후 autoConnect 한 번 재등록"]
    E -->|상태 변경| H["이번 재등록 요청 종료"]
    F --> B
```

장기 대기 기준을 넘긴 뒤 들어온 근접 이벤트를 사용한다. 같은 범위 안에서 새 감지 이벤트가 오지 않는 경우는 대상 팟치만 짧게 검색하는 방법을 실기기에서 별도로 검증한다. **초기 검증 기준은 3분**으로 제안한다. 이전 수면 로그에서 재연결 전 데이터 공백이 약 2분 31초까지 있었으므로, 검증 중 기본 `autoConnect`에 먼저 시간을 주기 위한 값이다. 감지 이벤트마다 재등록은 최대 한 번 실행한다. 같은 연결 끊김에서 추가 재등록을 하려면 새 근접 확인과 재시도 간격 조건을 충족해야 한다. 데이터 수신이 돌아오면 장기 대기 상태를 초기화한다. [현재 GATT 복구 코드](../app/src/main/java/com/leejang/sleeptandard/Potch/PotchBleManager.kt#L1710) · [Android autoConnect 설명](https://developer.android.com/develop/connectivity/bluetooth/ble/background#connect-to-a-device)

## 3. 프로세스가 종료된 경우

```mermaid
flowchart TD
    A["OS가 START_STICKY 서비스를 재생성"] --> D["공통 복구 검사"]
    B["Android가 팟치 감지 후 컴패니언 서비스에 바인딩"] --> D
    C["기상 윈도우 시작 시 수신 서비스가 없음"] --> D
    D --> E{"현재 수면 세션과 등록 팟치가 유효한가?"}
    E -->|예| F["기존 포그라운드 서비스 확보"]
    E -->|복구 대상 아님| K["센싱 복구 요청 종료"]
    F --> G["등록 주소로 GATT 연결 시작"]
    G --> H["센서 알림 구독 및 ACTIVE 명령"]
    H --> I["새 패킷을 기존 BIN과 CSV에 이어쓰기"]
```

공통 검사는 저장된 세션 ID·revision, 등록 팟치, 권한, 사용자 종료 이력을 읽는다. `SCHEDULED`는 현재 예약과 일치할 때, `RINGING`은 해당 알람이 현재 울리는 동안 복구 대상으로 본다. 컴패니언 콜백에서는 동반 기기 식별 정보도 대조한다. 기존 서비스가 실행 중이면 그 서비스에 요청을 전달하고, 서비스가 없으면 조건을 다시 확인해 `connectedDevice` 포그라운드 서비스를 시작한다. [수면 세션 정책](../app/src/main/java/com/leejang/sleeptandard/Potch/AlarmLogSession.kt) · [START_STICKY 문서](https://developer.android.com/reference/android/app/Service#START_STICKY)

세 진입점은 기존 포그라운드 서비스의 메인 스레드에서 직렬로 처리한다. 같은 세션과 팟치로 GATT 설정 또는 실제 수신이 진행 중이면 후속 요청은 현재 결과를 기다린다. 재등록을 예외적으로 허용하는 조건은 2번 흐름에서만 검사한다. 새 GATT를 열기 직전에 세션 revision을 재확인해, 직전에 취소되거나 재설정된 알람의 늦은 이벤트를 걸러낸다. 복구 성공 기준은 **GATT 연결 → 센서 알림 구독 → 첫 패킷 저장**이다.

## 4. 알람을 취소·종료하거나 연동을 해제한 경우

```mermaid
flowchart TD
    A["알람 취소 또는 울린 알람 종료"] --> B["세션 상태를 저장하고 복구 요청 취소"]
    B --> C{"팟치 연결이 살아 있나?"}
    C -->|예| D["최대 5분 추가 센싱"]
    C -->|연결 끊김| E["로그 마감"]
    D -->|시간 만료 또는 연결 끊김 또는 즉시 저장| E
    D -->|취소 후 5분 내에 연결 상태로 재설정| F["같은 세션으로 복귀하고 감지 재개"]
    G["팟치 연동 해제"] --> H["감지 중지 후 시스템 동반 기기 연결 관계 삭제"]
```

- **5분은 추가 센싱 시간**이다. 활성 수면 중 BLE만 끊겼다면 재연결까지 5분을 넘겨도 동일 세션에 이어 쓴다. 알람을 취소하거나 종료하면 기존 정책에 따라 추가 센싱에 들어가며, 이 기간에 BLE가 끊기거나 사용자가 즉시 저장을 누르면 마감한다. 울린 알람을 종료한 뒤에 새 알람을 설정하면 새 세션으로 기록한다. [기존 추가 센싱 정책](./foregroundService%20개편.md)
- 추가 센싱 진입과 세션 마감 시 근접 감지를 중지하고 대기 중인 복구를 무효화한다. 연동 해제 시에는 등록 정보를 지우고 시스템 association도 해제한다. Android의 **실행 중인 앱** 화면에서 사용자가 앱을 중지한 경우에는, 직전 센싱 PID에 대응하는 `REASON_USER_REQUESTED`가 확인되면 해당 수면의 자동 복구를 보류하고 사용자가 다시 연결할 때 해제한다. Android는 이 사용자 중지 시 앱에 종료 콜백을 전달하지 않는다. [시스템 동반 기기 해제](https://developer.android.com/develop/connectivity/bluetooth/companion-device-pairing) · [Android 사용자 중지 동작](https://developer.android.com/develop/background-work/services/fgs/handle-user-stopping)

## 확인할 시나리오

| 실기기 상황 | 확인할 결과 |
| --- | --- |
| 화면을 잠근 뒤 팟치를 범위 밖으로 가져갔다가 다시 가까이 둠 | 앱 화면을 띄우지 않고 팟치가 다시 연결된다. 짧은 끊김은 기존 `autoConnect`로 처리하고, 장기 대기 중에는 근접 확인 뒤 재등록이 한 번만 기록된다. |
| 알람을 유지한 채 5분 넘게 BLE가 끊겼다가 복구됨 | 기존 수면 세션 ID와 파일을 사용하고, 끊긴 구간은 타임스탬프 공백으로 남는다. |
| 수면 중 앱 프로세스 종료를 모의한 뒤 팟치를 다시 감지시킴 | 새 PID에서 센싱이 재개된다. `START_STICKY`와 근접 콜백이 같이 들어와도 GATT 연결 한 건과 같은 수면 세션의 기존 파일 이어쓰기가 확인된다. |
| 기상 윈도우 시작 시 수신 서비스가 내려가 있음 | 유효한 예약을 확인하고 각성점수 모니터링과 함께 BLE 복구를 시작한다. |
| 추가 센싱 중 BLE 끊김 또는 즉시 저장 버튼 누름 | 로그가 마감된다. 이후 지연된 팟치 감지 이벤트로 센싱 알림이 재등장하지 않는다. |
| 동반 기기 등록 취소, 연동 해제, 다른 팟치 탐지 | 현재 등록과 수면 상태에 맞는 동작을 유지한다. 특히 기존 팟치의 늦은 이벤트가 새로 등록한 팟치의 연결을 바꾸지 않는다. |

검증 로그에는 복구 계기, PID, 수면 세션 ID, 발견·재등록·구독·첫 저장 시각을 남긴다. **삼성 실기기에서 화면이 꺼진 상태의 근접 이벤트 수신**, 팟치의 재광고 여부, 재연결까지 걸리는 시간을 첫 검증 대상으로 삼는다.
