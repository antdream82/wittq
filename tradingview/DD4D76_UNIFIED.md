# TQQQ dd4d76 · 통합 인디케이터

기존 Production과 Companion의 고정 전략 엔진(f_step)을 바이트 단위로 유지한 단일 Pine v6 인디케이터다. 2026-12-12 일봉 초기화 문제에 대응하여 요청 길이 및 진단 표시를 개선했다. Android, 전략 파라미터, TQQQ 정규장 기준 Official, VIX 최종 종가 처리, NEXT_CLOSE 및 분할 검증은 변경하지 않았다. 두 기존 파일은 롤백용으로 보존한다.

## 적용

[통합 인디케이터](tqqq_dd4d76.pine)를 Pine Editor의 새 인디케이터에 붙여 넣는다. 차트에서는 기존 두 스크립트 대신 통합본 한 개만 사용한다.

| 호스트 | 시간봉 | 역할 |
|---|---|---|
| 표준 NASDAQ:TQQQ | 15분 | 시각화, 상세 CSV, 선택적 알림 |
| 표준 NASDAQ:TQQQ | 그 외 분봉 및 1D | 시각화 전용 |
| 표준 BATS:TQQQ, NASDAQ_DLY:TQQQ | 분봉 및 1D | 시각화 전용 |

입력 심볼은 기본 NASDAQ:TQQQ, NASDAQ:QQQ, AMEX:SPY, CBOE:VIX로 유지한다. 알림은 실제 표준 NASDAQ:TQQQ 15분 차트와 기본 NASDAQ:TQQQ 입력이 일치할 때만 허용한다. 호스트 이름과 시세 접근 권한은 별개이므로 실제 지연 여부를 확인해야 한다. 24h 세션을 권장하며 호스트 틱 없이 갱신할 수는 없다. 일봉·다른 분봉의 과거 마커나 현재값은 호스트 봉 병합 특성에 따라 표시 시점이 다를 수 있다.

- Show SMA130 on chart: 기본 켜짐.
- Show buy/sell and transition markers: 기본 켜짐. 작은 원 대신 파란 BUY, 보라 SELL의 큰 흰 글씨 라벨을 봉 위아래에 표시한다. CT 진입·종료, CT STOP 및 R4 ADD는 서로 겹치지 않도록 이벤트 라벨로 표시한다. 공식 신호에도 마우스를 올리면 판단일, 비중 변경, 사유, RV20/RV40, VIX 및 CT1 잠금 상태를 표시한다. 모델 체결일 모드에서는 체결 수량·가격과 당일 새 판단을 구분하여 표시한다.
- Show reconstructed historical trades: 기본 켜짐. 2026-09-21 이전 일봉 기반 복원 이력도 BUY*, SELL*, CT BUY*, CT EXIT*, CT STOP*, R4 ADD*로 분류한다(해당 이벤트 발생 시). 과거와 공식 신호는 동일한 분류와 상세 툴팁을 사용하며, 과거 툴팁에는 해당 일자의 VIX 최종값 및 2거래일 전 확정 VIX를 표시한다. 별표가 있는 라벨은 사후 재구성값이며 당시 Official 알림이 아니다. 원래 판단 날짜에 배치되지만 해당 VIX 최종값은 다음 거래일에 확인한다. TradingView가 로드한 차트 범위와 최대 라벨 500개 제한 내에서 표시한다.
- Buy/sell marker basis: 기본 Target change(목표 비중 변경일). Modeled next-close fill은 기존 모델의 체결일과 체결 방향을 표시한다. 실제 증권사 체결 내역이 아니다. 이 선택은 화면만 바꾸며 장부·Official·Preview·알림은 그대로 유지한다. 초기 209일 계산 준비 구간에는 거래 이력을 만들지 않는다.
- Show contrarian active background: 기본 꺼짐.
- 메인 차트 통합(overlay=true): 목표 비중·수익률·검증값은 Data Window 및 테이블에 표시하고 가격축에는 SMA130과 마커만 표시한다.
- 초기화 방식은 모든 요금제에서 동일하며 선택 옵션을 제거했다. 2026-09-21 이전에는 VIX 최종 일봉으로 초기화하고, 그날부터는 TQQQ 정규장 마감 시점의 VIX 분봉을 요구한다. 일봉 요청 1,350개, 하위 분봉 요청 한도 75,000개로 고정한다. 기존 엄격 모드는 2020-11-27 조기 폐장일 정합성 실패가 관측되어 통합본에서 제거했다. 이전 초기화 구간을 정확한 마감 시점 재현이라고 간주하지 않는다.
- Debug / Parity mode: 기본 꺼짐. 상세 CSV의 53필드 복원 계약은 NASDAQ:TQQQ 15분 차트에서만 활성화한다. 알림 활성화 여부와 독립적이다.

## 알림

실수로 중복 운용하지 않도록 Enable alerts (NASDAQ:TQQQ 15m only)는 기본 꺼짐이다. 실제 시험을 통과한 뒤 이 옵션을 켜고 TradingView에서 Any alert() function call 조건으로 새 알림을 생성한다. 기존 Send daily close confirmation / Send provisional target changes 설정을 그대로 사용한다. 알림 준비 상태는 ALERT READY로 표시하며, 실제 서버 알림이 생성됐음을 의미하지 않는다. 기존 알림은 스크립트와 차트 입력의 스냅샷을 사용하므로 자동 이전되지 않는다. 새 알림의 동작을 확인하고 기존 알림을 정리한다.

## 검증

고정 전략 계산부와 기존 Production의 숫자 Plot 및 CSV v1 규격을 유지했다. 5일로 제한했던 분할 검증용 일봉 요청을 historyBars + 10으로 통일했다. 계산 불가 시 최초 누락과 현재 입력 정합성 진단을 표시한다. 데이터 누락을 건너뛰거나 임의 종가로 대체하지 않는다. 정적 Plot count는 43(숫자 42, 배경 1)이며 과거와 공식 매매 마커는 모두 label 객체이므로 Plot count에 포함되지 않는다. 라벨은 공통 500개 한도를 사용하며 Plot 64 한도까지 21개 여유가 있다. 기존 두 파일의 60개 합산 호출을 하나의 인디케이터로 정리한 것이다. 사용자가 별도 DATA CHECK 진단본을 NASDAQ:TQQQ 일봉에 적용한 결과 1,360개 일봉 중 1,358개 연속 처리, 2026-12-11 Official, 최초 누락 없음이 확인됐다. 현재 옵션 제거 및 과거 마커 추가본의 실제 재컴파일·표시 위치·마우스 툴팁·실시간 알림·무료 플랜 실행시간은 미검증이다.

통합 검증기는 검토된 전달부 수정만 허용한 기존 공통부 및 고정 계산부 일치, 호스트 가드, Plot 구조, 알림 게이트, 기존 CSV 출력 규격을 검사한다. 연구 환경에서는 비공개 동결 자료로 Long/Actual 전수 재생도 가능하다. 공개 저장소에는 비공개 기준 데이터나 연구 결과를 포함하지 않는다.

기존 [마감 계약과 검증 안내](DD4D76_CLOSE_REVIEW.md)의 시세 정합, 분할, 마감·VIX·Preview 및 CSV 검증 규칙은 통합본에도 적용한다. 초기화 방식은 이 문서의 고정 계약을 따른다. 차트 조건과 알림 설정은 이 문서를 우선한다. 실제 수신값과 새로고침 이후 일관성은 별도로 확인해야 한다. 일봉 호스트는 정규장 종료 후 별도 틱이 없으면 VIX 최종 종가 및 장외 Preview가 갱신되지 않을 수 있으므로 실시간 관측에는 15분 24h 차트를 권장한다.

## 공개 저장소에서 실행

```sh
python -m pip install numpy pandas
python tradingview/verification/verify_dd4d76_unified.py
python tradingview/verification/verify_dd4d76_close.py --basic --market market.csv --tv unified.csv
```

두 번째 명령은 독립 시장 입력과 실제 통합본 CSV가 있을 때 사용한다. 통합본은 일봉 초기화 계약으로 고정했으므로 구형 검증기의 `--basic` CLI 인자를 항상 지정한다. 이는 TradingView 설정 옵션이 아니다. `--frozen`은 비공개 연구 환경 전용이다.
