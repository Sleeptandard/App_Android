# Sleeptandard App — Android

**Sleeptandard (SoA / Potch)** 네이티브 Android 애플리케이션 저장소입니다. [`Sleeptandard/App_iOS`](https://github.com/Sleeptandard/App_iOS) 와 동일한 BLE 통신(`Potch v6.3.0` / `v6.4.0`), 바이너리/이벤트 CSV 로깅, 온디바이스 **`DP v2.0` + `AIC v1.1`** 실시간 스마트 알람 패리티(Parity) 구현을 목표로 합니다.

> **전체 프로젝트 정본 가이드**: 전체 구조, 표준 클론 스크립트 및 협업·보안 규칙은 [`Sleeptandard/Docs`](https://github.com/Sleeptandard/Docs) 를 참고하세요.

---

## 1. 전체 레포지토리 구성

| 로컬 경로 | GitHub 레포지토리 | 역할 |
| :--- | :--- | :--- |
| `Firmware/` | [`Sleeptandard/Firmware`](https://github.com/Sleeptandard/Firmware) | `v630/`(양산형) · `v640/`(연구용) 펌웨어 |
| `App/iOS/` | [`Sleeptandard/App_iOS`](https://github.com/Sleeptandard/App_iOS) | Swift/SwiftUI iOS 앱 (기준 레퍼런스) |
| `App/Android/` *(현재)* | [`Sleeptandard/App_Android`](https://github.com/Sleeptandard/App_Android) | Android 앱 (iOS 패리티 타깃) |
| `SleepAnalyzer/` | [`Sleeptandard/SleepAnalyzer`](https://github.com/Sleeptandard/SleepAnalyzer) | Python 640 AIC 플랫폼 (`DP` → `AIC` → `Visualizer`) |
| `Docs/` | [`Sleeptandard/Docs`](https://github.com/Sleeptandard/Docs) | **전체 구조·스펙·협업 규칙 정본** |

---

## 2. 브랜치 · PR 및 공유 규칙

1. **`main` 브랜치는 항상 최신 검증 기준 상태**를 유지합니다.
2. 이후 모든 개발·수정은 **`main` 하위 브랜치**(`feat/<기능명>`, `fix/<이슈명>`)에서 진행한 뒤 **Pull Request(PR)**를 통해 `main`에 병합합니다.
3. **커밋 금지 항목**: 원시 생체 데이터(`*.bin`, `*.csv`, `SleepRawData/`), 빌드 산출물(`.gradle/`, `build/`, `*.apk`, `*.aab`), 서명키·로컬 설정(`*.jks`, `*.keystore`, `local.properties`).
4. 테스트에 필요한 실측 `.bin` / `.csv` 샘플은 별도 클라우드 스토리지에서 공유받아 사용합니다.

---

## 3. iOS 패리티 구현 참고 가이드

### 기준 코드 (`Sleeptandard/App_iOS`)
- **BLE · 패킷 · 로깅**: `SoA_v2.0.0/BLEManager.swift`, `DataProcessor.swift`, `BinaryLogger.swift`
- **온디바이스 DP v2.0 + AIC v1.1 (`SoA_v2.0.0/SmartAlarm/`)**:
  - `ChunkAssembler1s.swift` / `CausalFilters.swift`
  - `SwiftECGEngine.swift` (2026-12-04 ECG R-peak 임계치 복구 로직 포함)
  - `SwiftPPGEngine.swift` / `SwiftRespEngine.swift` / `SwiftHRVSpectral.swift`
  - `SwiftDPProcessor.swift` / `SwiftAICCalculator.swift`
  - `SmartWakeTriggerEngine.swift` / `SmartAlarmCoordinator.swift` / `SessionEventCSVLogger.swift`
- **인증 연동 참고**: `App_iOS/docs/android-auth-parity.md`

### 필독 규격 문서 (`Sleeptandard/Docs`)
- `specs/POTCH_V640_PROTOCOL_AND_LOGGING.md` — BLE GATT UUID, 패킷 포맷, `.bin` 로깅
- `specs/BLE_PAIRING_AND_RECONNECT_SPEC.md` — 1:1 본딩, 재연결, Deep Sleep 전환(`0x12`)
- `specs/DP_AIC_ARCHITECTURE_AND_FEATURES_SPEC.md` — DP 49 Features & AIC v1.1 온디바이스 구현 규격
- `specs/DP_V2_GUIDE_AND_COMPARISON.md` — Strictly Causal DP v2.0 가이드
- `specs/SMART_WAKE_ALGORITHM_SPECIFICATION.md` — 스마트 기상 트리거 조건 및 상태 머신
- `specs/SESSION_EVENT_CSV_SPEC.md` — `potch640_events_*.csv` 세션 이벤트 및 스냅샷 CSV 규격
- `specs/IOS_ALARM_AND_BACKGROUND_LOGIC.md` — 백그라운드 BLE 유지, 알람 스케줄링·해제 로직
- `devlogs/devlog640_ecg_hr_threshold_recovery.md` — 최신 ECG R-peak 복구 패치 내역

---

## 4. 프로젝트 모듈 및 기존 문서

- `app/` — Android 모바일 앱 모듈 (`build.gradle.kts`, `settings.gradle.kts`)
- `wear/` — Wear OS 모듈
- 기존 구현 메모: [`IMPLEMENTATION_SUMMARY.md`](./IMPLEMENTATION_SUMMARY.md), [`LOG_TRANSFER_GUIDE.md`](./LOG_TRANSFER_GUIDE.md), [`AUTO_TRANSFER_UPDATE.md`](./AUTO_TRANSFER_UPDATE.md)
