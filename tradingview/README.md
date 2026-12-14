# Active TQQQ strategy · 153333

**Use [tqqq_153333.pine](tqqq_153333.pine)** with the Android 153333 profile.
See [153333.md](../153333.md) for exact parameters, migration, limitations and verification.
The 5ad83a and dd4d76 scripts are historical rollback references, not the active strategy.
R4 uses the previous equity session final VIX. Preview waits until that final print is available. Alerts are disabled by default. Use the existing canonical 15-minute TQQQ alert host and recreate alerts explicitly when switching scripts.

---

# dd4d76 · TradingView Pine v6

**최신 권장본: [통합 인디케이터](tqqq_dd4d76.pine)** ([설정·검증 안내](DD4D76_UNIFIED.md)). 기존 Production/Companion을 동시에 사용할 필요가 없다. 기존 두 파일은 호환·롤백용으로 보존한다.

Android 전략 `dd4d76c3ff2b`와 같은 판단 파라미터 및 NEXT_CLOSE 체결 계약의 TQQQ 정규장 마감 검토본이다.

| 파일 | 역할 |
|---|---|
| [Production Signal](tqqq_dd4d76_close_production_signal.pine) | NASDAQ:TQQQ 표준 15분봉, Official 및 Preview 알림 |
| [Companion Display](tqqq_dd4d76_close_companion_display.pine) | NASDAQ/BATS:TQQQ 표준 분봉·일봉, 시각화 전용 |
| [설정 및 검증 안내](DD4D76_CLOSE_REVIEW.md) | 세션, Basic 초기화, 분할, VIX, CSV 규격 및 인수 시험 |
| [공개 검증기](verification/verify_dd4d76_close.py) | 정적 검사 및 사용자 제공 시장 입력·CSV 대조 |

2026-12-12 기준: 로컬 산술 및 패리티 회귀 검증 완료. 실제 TradingView 컴파일, Basic 실행 성능 및 실시간 알림은 미검증이다. 기존 운영 스크립트와 알림은 변경하지 않았다. 각 Pine 파일은 독립적인 indicator다. 검증 전 시험 차트에 적용한다. 루트의 `main_v3_tqqq.pine`은 이전 버전으로 보존한다.

공개 저장소에는 비공개 연구 데이터, 계좌 데이터, 시드, 동결 원장 또는 연구 결과 파일을 포함하지 않는다.
