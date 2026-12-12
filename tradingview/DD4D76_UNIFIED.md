# TQQQ dd4d76 · 통합 인디케이터

기존 Production과 Companion의 공통 계산부를 바이트 단위로 유지한 단일 Pine v6 인디케이터다. Android, 전략 파라미터, TQQQ 정규장 기준 Official, VIX 최종 종가 처리, NEXT_CLOSE 및 분할 검증은 변경하지 않았다. 두 기존 파일은 롤백용으로 보존한다.

## 적용

[통합 인디케이터](tqqq_dd4d76.pine)를 Pine Editor의 새 인디케이터에 붙여 넣는다. 차트에서는 기존 두 스크립트 대신 통합본 한 개만 사용한다.

| 호스트 | 시간봉 | 역할 |
|---|---|---|
| 표준 NASDAQ:TQQQ | 15분 | 시각화, 상세 CSV, 선택적 알림 |
| 표준 NASDAQ:TQQQ | 그 외 분봉 및 1D | 시각화 전용 |
| 표준 BATS:TQQQ, NASDAQ_DLY:TQQQ | 분봉 및 1D | 시각화 전용 |

입력 심볼은 기본 NASDAQ:TQQQ, NASDAQ:QQQ, AMEX:SPY, CBOE:VIX로 유지한다. 알림은 실제 표준 NASDAQ:TQQQ 15분 차트와 기본 NASDAQ:TQQQ 입력이 일치할 때만 허용한다. 호스트 이름과 시세 접근 권한은 별개이므로 실제 지연 여부를 확인해야 한다. 24h 세션을 권장하며 호스트 틱 없이 갱신할 수는 없다. 일봉·다른 분봉의 과거 마커나 현재값은 호스트 봉 병합 특성에 따라 표시 시점이 다를 수 있다.

- Show SMA130 on chart: 기본 켜짐.
- Show official transition markers: 기본 켜짐. 비중 증감, Contrarian 진입·종료, CT1, R4 catch-up을 메인 차트에 표시한다.
- Show contrarian active background: 기본 꺼짐.
- Show target lines in lower pane: 기본 켜짐. 끄면 해당 값은 Data Window에 남는다.
- Basic · daily VIX warmup: 기존과 동일, 기본 꺼짐.
- Debug / Parity mode: 기본 꺼짐. 상세 CSV의 53필드 복원 계약은 NASDAQ:TQQQ 15분 차트에서만 활성화한다. 알림 활성화 여부와 독립적이다.

## 알림

실수로 중복 운용하지 않도록 Enable alerts (NASDAQ:TQQQ 15m only)는 기본 꺼짐이다. 실제 시험을 통과한 뒤 이 옵션을 켜고 TradingView에서 Any alert() function call 조건으로 새 알림을 생성한다. 기존 Send daily close confirmation / Send provisional target changes 설정을 그대로 사용한다. 알림 준비 상태는 ALERT READY로 표시하며, 실제 서버 알림이 생성됐음을 의미하지 않는다. 기존 알림은 스크립트와 차트 입력의 스냅샷을 사용하므로 자동 이전되지 않는다. 새 알림의 동작을 확인하고 기존 알림을 정리한다.

## 검증

계산 공통부와 기존 Production의 숫자 Plot 및 CSV v1 규격을 그대로 유지했다. 표시 옵션 및 알림 호스트 가드만 추가했다. 정적 Plot count는 49(숫자 42, 마커 6, 배경 1)이며 64 한도까지 15개 여유가 있다. 기존 두 파일의 60개 합산 호출을 하나의 인디케이터로 정리한 것이다. 실제 TradingView 컴파일·Plot count·Basic 성능은 미검증이다.

통합 검증기는 공통부 바이트 일치, 호스트 가드, Plot 구조, 알림 게이트, 기존 CSV 출력 규격을 검사한다. 연구 환경에서는 비공개 동결 자료로 Long/Actual 전수 재생도 가능하다. 공개 저장소에는 비공개 기준 데이터나 연구 결과를 포함하지 않는다.

기존 [마감 계약과 검증 안내](DD4D76_CLOSE_REVIEW.md)의 시세 정합, 분할, Basic 초기화, 마감·VIX·Preview 및 CSV 검증 규칙은 통합본에도 적용한다. 차트 조건과 알림 설정은 이 문서를 우선한다. 실제 수신값과 새로고침 이후 일관성은 별도로 확인해야 한다.


## 공개 저장소에서 실행

```sh
python -m pip install numpy pandas
python tradingview/verification/verify_dd4d76_unified.py
python tradingview/verification/verify_dd4d76_close.py --market market.csv --tv unified.csv
```

두 번째 명령은 독립 시장 입력과 실제 통합본 CSV가 있을 때 사용한다. Basic 초기화 옵션으로 내보냈다면 `--basic`을 추가한다. `--frozen`은 비공개 연구 환경 전용이다.
