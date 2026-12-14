# Android Pre-AIC의 `events.csv` 미산출 항목

현재 iOS의 AIC v1.1(`aic_v1_1`)은 각성점수와 함께 수면 단계, 단계별 확률, Deep Veto, 수면 깊이, 신호 일치도를 산출한다. Android의 Pre-AIC(`android_pre_aic`)는 미세움직임·심박·심박변이도·호흡수·호흡변이도 점수를 종합해 최종 각성점수를 계산한다. Pre-AIC에는 AIC v1.1의 해당 출력 8개를 산출하는 로직이 없으며, 최종 각성점수에서 그 값들을 역산할 수도 없다.

| 미산출 항목 | CSV 컬럼 |
| --- | --- |
| 수면 단계 | `sleep_stage` |
| 수면 단계·각성 확률 | `p_deep_n3`, `p_rem`, `p_light`, `p_arousal` |
| Deep Veto | `is_deep_veto` |
| 수면 깊이 | `deep_depth` |
| 신호 일치도 | `concordance` |

통합 세션 번들 규격 §4.6에 따라 Android는 공통 26개 컬럼을 유지하고, `model_id`에 `android_pre_aic`, `aic_score`에 기존 `final_score`를 기록한다. 위 8개 컬럼은 Android Pre-AIC에서 산출되지 않는 값이므로 빈칸으로 둔다.
