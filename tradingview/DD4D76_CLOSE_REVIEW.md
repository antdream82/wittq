# dd4d76c3ff2b · TQQQ 정규장 마감 검토본

이전 두 스크립트와 운영 알림은 그대로 둔다. 이번 검토본은 기존 판단 파라미터와 NEXT_CLOSE 순서를 유지한다. TQQQ 정규장 마감에 끝난 VIX 15분봉의 마지막 관측값을 당일 판단에 사용한다. 이는 공급사가 제공한 구간 종가이며 거래소의 매 틱을 독립적으로 기록한 값과 차이가 날 수 있다.

| 파일 | 용도 | 차트 |
|---|---|---|
| [Production Signal](tqqq_dd4d76_close_production_signal.pine) | 공식 신호, 별도 Preview 알림, Debug / Parity CSV | 표준 NASDAQ:TQQQ 15분, 야간 갱신은 24h 권장 |
| [Companion Display](tqqq_dd4d76_close_companion_display.pine) | 시각화 전용, SMA130, 상태 및 마커, 간단한 Debug | 표준 NASDAQ:TQQQ 또는 BATS:TQQQ 분봉과 1D |
| [검증기](verification/verify_dd4d76_close.py) | 두 파일 공통부 확인, 기존 53열 복원, 독립 입력 및 Python 스칼라 장부 비교 | 로컬 Python |

## 시간외와 야간 시세

[TradingView 세션 문서](https://www.tradingview.com/pine-script-docs/concepts/sessions/)의 주식 정규장과 장전·장후 식별자는 각각 `session.regular`와 `session.extended`다. [24h 차트](https://www.tradingview.com/blog/en/overnight-session-59441/)는 지원 종목에서 정규장, 장전·장후, BOATS 야간을 결합한다. 일봉 이상은 주 거래소 세션을 따른다. 시간 범위를 나타내는 `24x7`으로 거래소 데이터가 추가되지는 않는다. 모든 심볼에 공통으로 적용할 고정 24h Pine 식별자는 확인하지 못했다.

- 세 ETF는 호스트가 정규장이면 extended를 요청하고, 다른 세션이면 실제 `syminfo.session`을 사용한다. 심볼이 해당 이름을 지원하지 않으면 기본 세션으로 돌아갈 수 있다. 별도로 TradingView 내 BOATS 1분봉을 요청해 ET 20시~04시 사이에 관측된 더 최신 가격만 선택한다. 잘못된 심볼은 결측으로 처리한다. 호스트 종가는 판단에 사용하지 않는다.
- 공개 [TQQQ](https://www.tradingview.com/symbols/NASDAQ-TQQQ/), [QQQ](https://www.tradingview.com/symbols/NASDAQ-QQQ/), [SPY](https://www.tradingview.com/symbols/AMEX-SPY/)의 night_symbol은 각각 BOATS_LS 접두사를 사용했다. 별도 공개 [BOATS:TQQQ](https://www.tradingview.com/symbols/BOATS-TQQQ/), [BOATS:QQQ](https://www.tradingview.com/symbols/BOATS-QQQ/), [BOATS:SPY](https://www.tradingview.com/symbols/BOATS-SPY/)에는 2026-12-11 ET 03시 59분대에 갱신된 가격이 있었다. 이 세 심볼을 대체 요청에 쓴다. 계정별 Pine 권한, 1분봉 연속성, 실시간 지연은 별도 확인이 필요하다. [BATS 공개 페이지](https://www.tradingview.com/symbols/BATS-TQQQ/)는 NASDAQ:TQQQ로 해석됐다.
- 가격 옆 ET는 분봉 시작 또는 일봉 종료 시각이다. ASOF는 해당 시각의 관측을 뜻한다. Pine에서 실시간 틱이 없거나, 다른 세션·2분 초과·정규장 보관값이면 LAST다. Android는 조회 실패나 보관값, 세션 변경, 5분 초과 시 LAST다. 세 ETF 시각 차이가 60초를 넘으면 경고한다. LAST나 시각 차이가 있어도 참고용 계산을 유지하고 Preview 통지는 제한한다. VIX CLOSED는 정상이며 마지막 값으로 계산한다.
- 장외 갱신이 필요하면 표준 분봉 24h 차트를 선택한다. 호스트가 멈추면 마지막 화면과 시각도 그대로 남는다. 일봉에는 장외 틱 제한을 표시한다. 실시간 차트와 마지막 관측 시각을 함께 확인한다. 거래소 지연이나 수정으로 다른 차트에서 표시되는 순간은 달라질 수 있다.

## 분할 효력일과 가격 단위

[Nasdaq ETA 2026-46](https://www.nasdaqtrader.com/TraderNews.aspx?id=ETA2026-46), [기업행위 FAQ](https://www.nasdaq.com/docs/global-trading-hours-corporate-actions-faqs) 및 [SEC SR-NASDAQ-2026-100](https://www.govinfo.gov/content/pkg/FR-2026-11-27/pdf/2026-24071.pdf)에 따라 Nasdaq 주상장 종목의 정방향 및 역분할은 시장 효력일을 사용한다. 2026-12-06 시작 세션부터 전날 장후 종료와 21시 ET 사이에 정지하고 통상 효력일 08시 ET에 재개한다. 재개가 늦을 수 있다. SPY에는 다른 주상장 시장의 일정이 적용될 수 있다. 거래소 재개와 공급사 조정은 별도로 확인한다.

- [ProShares TQQQ 2:1 사례](https://www.proshares.com/press-releases/proshares-announces-etf-share-splits5)에서 기준일은 2025-11-18, 지급일은 11-19, 시장 효력일은 11-20이다. [Yahoo 이벤트](https://query1.finance.yahoo.com/v8/finance/chart/TQQQ?period1=1762732800&period2=1764374400&interval=1d&events=div,splits)는 11-20 09:30 ET와 2:1을 반환했다. 이 타임스탬프는 날짜 판별용이다. 과거 일봉의 현재 응답으로 당시 조정 완료 시각을 알 수 없다.
- Android는 거래일 직전 달력일 20시부터 짧은 일봉 중첩 구간에서 이벤트를 확인한다. 누락한 경우 다음 실행 및 재개 시세에서 재확인한다. 통상 20거래일을 비교하고 최소 10개가 필요하다. 예정 ID, 적용 ID, 버전 및 사후에 식별된 배율을 종목별로 관리한다. 조정 완료 이력으로 교체할 때 SQLite 트랜잭션에 버전을 포함한다. 가격 버전이 달라지면 이전 시세 캐시를 재사용하지 않는다. VIX는 제외한다.
- [Pine의 기업행위 데이터](https://www.tradingview.com/pine-script-docs/concepts/other-timeframes-and-data/)는 `request.splits`의 분자와 분모를 확인한다. 주식 일봉과 분봉 및 BOATS의 요청에는 같은 `adjustment.splits` 옵션을 명시한다. 이미 조정된 OHLC에 비율을 다시 곱하지 않는다. VIX 시계열은 그대로 둔다.
- 두 플랫폼 모두 시세만으로 분할 비율을 결정하지 않는다. Android는 같은 일자의 중첩값과 실제 재개 시세를 확인한다. Pine은 확정일 종가를 다시 대조한다. 이벤트가 있으면 미조정 가격 쪽에 더 가까운 시세를 보류한다. 배율 1.25 이상 또는 0.8 이하의 급변은 추가 확인 대상으로 삼는다. 실제 급등락이어도 자료가 부족하면 잠시 보류될 수 있다. 판정이 불확실하면 `SPLIT SYNC`를 표시하고 Preview와 통지를 중단한다.
- Pine은 사전 공시를 보장하지 않는다. 분할 발표 전후에 BOATS와 주 거래소가 서로 다른 시점에 조정되거나 모든 피드가 동시에 잘못된 단위로 들어오면 판별에 한계가 있다. 실행 중 직전 일봉이 다시 조정되면 과거 작업 상태와 새 일봉을 합치지 않는다. 이 경우 공급 일치 후 새로고침이 필요할 수 있다. 동일 입력 기간을 새 단위로 재생해도 공급사 수정이나 실제 시작일 변경은 별도 영향이 있다.
- 실차트에서는 분할 전후 같은 기간의 정규 일봉, 장중 1분봉, BOATS 원천 시각 및 가격을 각각 대조한다. 양쪽 파일을 새로고침한 후 목표, 잠금, Runner, 수수료, 평가액을 비교한다. TQQQ 2:1에서는 과거 가격·평단·앵커가 절반이고 수량이 두 배다. QQQ·SPY에서는 TQQQ 수량과 가격 단위가 유지돼야 한다. 무조정 분봉 혼입, 실제 급락, 지연된 이벤트도 따로 재현한다.

## VIX와 Preview

| 상태 | 계산 | 통지 |
|---|---|---|
| ASOF | 최신값 | 허용 |
| CLOSED | 마지막 유효값 | 허용 |
| 산출 중 LAST | 참고용 | 보류 |
| 유효값 없음 | 보류 | 보류 |

ETF 시세 최신성, 60초 초과 불일치 및 분할 보류 조건은 별도로 적용한다. Android는 1분봉과 5분 신선도 기준을 사용한다. Pine은 15분봉의 시작 시각과 산출 세션을 기준으로 판단한다. VIX가 산출 중이어도 직전 산출 구간의 값은 LAST로 처리한다. Official 확정 및 알림은 Preview 통지 조건과 분리한다.

## Basic과 초기화

2026-12-12 확인한 [요금제 비교표](https://www.tradingview.com/pricing/)와 [Pine 제한](https://www.tradingview.com/pine-script-docs/writing/limitations/) 기준이다. 표의 계산 시간은 요금제의 Time limit for making calculations 표시값이다. Pine v6 문서는 전체 데이터셋 실행 시간이 계정별로 다르다고 설명하고 요금제 비교표를 참조한다. Basic의 별도 고정 초 수는 이 문서에서 제시하지 않는다. 단일 봉에서 각 루프에는 500ms 제한이 따로 있다. 두 값이 숫자로 같아도 적용 범위가 다르다. 실제 Basic 실행 한도와 이 스크립트의 소요 시간은 미실측이다.

| 플랜 | 계산 시간 | 차트 봉 | 하위 봉 | 기술 알림 | 추가 시장 데이터 구독 상한 |
|---|---:|---:|---:|---:|---:|
| Basic | 0.5초 | 5천 | 10만 | 0 | 0 |
| Essential | 40초 | 1만 | 10만 | 20 | 2 |
| Plus | 40초 | 1만 | 10만 | 100 | 4 |
| Premium | 40초 | 2만 | 10만 | 400 | 6 |
| Ultimate | 100초 | 4만 | 20만 | 1000 | 무제한 |

Pine 문서에는 별도로 Expert의 하위 봉 12.5만 한도가 있다. Basic은 장전·장후와 차트당 지표 두 개를 지원한다. 기술 알림과 차트 CSV 내보내기가 제외된다. 가격 알림 3개는 전략 알림과 별개다. 실제 거래소 지연과 야간 권한은 종목 및 계정에서 확인해야 한다. 고유 요청 기본 40개, Ultimate 64개, 튜플 합계 127개, 컬렉션당 10만 요소 제한이 있다. [메모리 오류 안내](https://www.tradingview.com/pine-script-docs/errors/overview/)에서 플랜별 메모리 바이트 한도는 확인하지 못했다.

- 기본 설정은 정규장 일봉 1,850개와 VIX 15분봉 최대 10만 개를 요청한다. 모든 판단에 해당 마감 분봉을 요구한다. `Basic · daily VIX warmup`은 두 파일에서 **같이** 선택한다. 일봉 1,350개, 하위 봉 상한 75,000개로 제한한다. 2026-09-21 이전은 다음 거래일에 확인한 전일 VIX 최종값으로 초기화만 하며 Official을 출력하지 않는다. 경계는 이번에 확보한 독립 15분봉 표본의 첫날이다. 그날부터는 종가 대체를 금지한다. 최초 유효 구간에서 5년 및 1,200일을 채우기 전에는 신호를 내지 않는다.
- 5년 약 1,255거래일에 하루 VIX 15분봉 52개를 가정하면 약 65,260개다. 1,350일은 약 70,200개, 1,850일은 약 96,200개다. 실제 보존 범위와 봉 수에 따라 달라진다. 5천 개의 호스트 분봉과 별도로 정규 일봉 문맥 안에서 계산한다. 상한 안에 들어간다는 산술만으로 수신 이력이나 실행 성공을 보장할 수 없다.
- ETF별 주 세션 최근 1,440개와 BOATS 최근 480개만 요청한다. 기존 요청 문맥 14개에 종목별 기준 일봉 대조 3개 및 일봉·호스트에서 ETF 분할 분자·분모 각 6개를 합해 소스상 최대 29개로 추산한다. 런타임의 중복 제거와 계정별 제공 여부는 미확인이다. 창 계산은 일봉에서 하고 하위 배열을 외부로 복사하지 않는다. Basic에서는 마지막 봉에만 Preview를 계산한다. 기간 경계, 시세 품질, 실제 최초 입력일이 달라지면 목표와 자산이 달라질 수 있다. 새로고침 시 입력 및 시작일을 대조한다.
- Basic 성능을 확인할 때 단일 지표와 두 지표 동시 적용을 나누어 로딩 시간, 시간 초과 및 메모리 오류, 첫 유효일, 실제 일봉 수, 마감 분봉 누락을 기록한다. 사용 가능하면 [Pine Profiler](https://www.tradingview.com/pine-script-docs/writing/profiling-and-optimization/)를 별도로 사용한다. 이 문서의 수치는 플랫폼 실측 성능을 나타내지 않는다.

## 거래일과 복원 한계

- 세 ETF는 정규장 1D의 거래일과 종료 시각이 모두 맞아야 한다. 시간외 호스트는 실행 기회를 제공한다. 동일 날짜의 정규장과 시간외 시세를 분리한다. [NYSE 일정](https://www.nyse.com/markets/hours-calendars)과 뉴욕 시간대를 사용한다. 특별 휴장은 양쪽 달력에 추가한다.
- 일반일 15시 45분 이상 16시 미만, 조기 폐장일 12시 45분 이상 13시 미만 구간을 사용한다. 시간 구간은 동부시간 기준이다. 종료 경계에서 시작하는 다음 분봉의 가격은 제외한다. 해당 구간의 유효한 종가를 확인하지 못하면 확정을 보류한다. 지연 시 마감 시각과 정확히 일치하는 확정 분봉만 받는다.
- R4는 당일 판단값을 두 주식 거래일 전 VIX 최종 종가로 나눈다. VIX 휴일 추가 관측은 거래일로 세지 않는다. 당일 최종값은 이후 Preview와 미래의 R4 분모에 반영한다. VIX Lock 연속 횟수는 Official에서 이어진다.
- Preview는 가장 최근 확정 상태의 복사본에 다음 정규 거래일 일봉 한 개만 추가한다. SMA는 직전 N−1개 합, Wilder RSI는 직전 평균, RV는 수익률 합과 제곱합, 기울기는 44일 가중합에 가상 관측 하나를 더한다. 가상 체결·잠금·확인 횟수·앵커를 장부에 기록하지 않는다. 가격 시각은 ET 분봉 시작 시각 또는 확정 일봉 종료 시각이다. ASOF는 공급 시각, LAST는 보유값, CLOSED는 VIX 산출 중단 구간이다.
- 호스트에 시간외·야간 틱이 있어야 표와 알림이 갱신된다. 정규장만 켠 차트나 공급이 멈춘 야간에는 다음 틱까지 화면이 그대로일 수 있다. 다른 ETF 시세가 오래됐으면 LAST를 표시하고 Preview 알림도 보류한다. 지연 데이터가 마감 뒤에도 안 들어오면 STALE 상태에서 다음 날로 건너뛰지 않는다.
- 두 파일의 공통부는 바이트 단위로 대조한다. Production은 거래일 키로 Official 중복을 차단한다. 기본값은 매일 확인 알림이며, 이 옵션을 꺼도 목표 변경·R4 차단 해제·추가 매수 의도는 하나의 알림으로 합친다. Preview는 대상일과 직전 통지 목표를 별도로 기억한다. 같은 알림 스트림의 OFFICIAL과 PREVIEW 접두사로 구분한다. Companion은 알림이 없다.
- Pine의 기본 설정은 정규 일봉 최대 1,850개를 요청한다. 완전한 첫 공통 구간부터 5년과 1,200거래일 조건을 모두 충족한 뒤 신호를 표시한다. 중간 누락은 과거 최종 VIX로 대체하지 않는다. 계산을 다시 시작하면 장부를 다시 구성한다. [하위 시간대 보존 범위, 중첩 요청과 gaps 동작](https://www.tradingview.com/pine-script-docs/concepts/other-timeframes-and-data/)에 따라 시작일이나 공급사 수정값이 바뀔 수 있다. 새로고침 이전과 동일한 장부, 알림 중복 방지, 완전한 무리페인트를 보장하지 않는다. 수신 측에서는 OFFICIAL의 전략 ID와 거래일로 중복을 제거할 수 있다.
- Android는 첫 체크포인트 전까지 기존 일봉을 이용해 초기화하고 그 이전을 마감 시점 복원 실적으로 집계하지 않는다. 이후 SQLite의 날짜별 확정값과 상태를 사용한다. 과거 일봉 정정이나 분할 재구축은 확정 레코드를 덮어쓰지 않는다. 장기 미사용으로 필수 15분봉이 공급사 보존 범위를 벗어나면 해당 시각의 관측을 복구할 때까지 확정을 보류한다. 플랫폼별 공급사와 초기 이력이 다르면 장부에 차이가 생길 수 있다.

## CSV v1

Production만 상세 비교에 사용한다. `parity_flags_v1`은 **4,194,304 + 각 참인 비트의 2ⁱ 합**이다. 하위 19비트가 데이터이며 19~21은 0으로 예약한다. 정수 나눗셈 `mask // 2**22`가 1이어야 한다. `(mask // 2**i) % 2`가 1이면 참이다. 소수, 다른 버전, 예약 비트, 날짜 중복, 마스크와 날짜의 한쪽 누락은 거부한다.

| 비트 | Book | 복원할 parity_ 필드 |
|---:|---|---|
| 0 | volRisk | vol_risk |
| 1 | spyRisk | spy_risk |
| 2 | panic | vix_panic_sell |
| 3 | vixLock | hard_vix_zero |
| 4 | hard | hard_risk, contrarian_risk_selected |
| 5 | releasing | release_status_code |
| 6 | latch | contrarian_episode_latched |
| 7 | cheap | contrarian_cheap |
| 8 | eligible | contrarian_eligible |
| 9 | active | contrarian_active |
| 10 | rawActive | raw_active |
| 11 | confirmed | confirmed |
| 12 | gate | r4 |
| 13 | lifted | lifted |
| 14 | blocked | blocked_today |
| 15 | deferred | deferred |
| 16 | locked | locked |
| 17 | catchFill | catchup_fill |
| 18 | stopped | exit_code가 2인지 추가로 대조 |

Production에서 마스크와 `parity_day`가 함께 있는 행만 공식 행으로 선택한다. 이 행의 `debug_canonical_tqqq_row`와 `parity_is_ready`는 1이다. 날짜 키는 UTC 자정 epoch ms다. `debug_decision_at`은 실제 종료 시각 epoch ms다. `debug_preview_day`는 예상 거래일이다. Companion은 같은 공식일을 여러 호스트 봉에서 표시하므로 Production CSV로 처리하지 않는다.

| 복원할 값 | 입력과 변환 |
|---|---|
| base_target, final_target | D-base target exposure, Official confirmed target을 각각 사용 |
| applied_target, actual_exposure | Applied %, Marked exposure %를 각각 100으로 나눔 |
| contrarian_price_sma_ratio | parity_price / parity_contrarian_sma |
| 그 외 숫자 | 동일 명칭의 개별 열 유지. 현금, 수량, 평가액, 체결가, 수수료, 거래손익, 진입 및 캠페인 앵커, RV 등을 정수로 묶지 않음 |

새로운 감사 열로 `debug_vix_two_final`, `debug_regular_qqq`, `debug_regular_spy`를 제공한다. 정수·Boolean은 정확히 일치해야 한다. 기존 비교기의 실수 허용치는 CSV에서 절대 1e-8, 상대 1e-10이며 Python 원장 비교에서는 절대 1e-10, 상대 1e-12다.

## Plot 예산

[TradingView 공식 계산 규칙](https://www.tradingview.com/pine-script-docs/writing/limitations/#plot-limits)을 적용했다. 모든 plot은 숫자 series 하나, 모든 plotshape는 조건 series 하나를 사용한다. 색·모양·크기는 상수다. Companion의 bgcolor는 series 색 하나를 사용한다. table, alert()는 0이며 alertcondition()은 없다. Debug를 끄거나 표시 위치를 바꿔도 전체를 센다. 검증기는 허용하지 않은 호출 형식이나 가변 색이 추가되면 산정을 중단한다.

| 스크립트 | plot | plotshape | bgcolor | 정적 plot count | 목표 |
|---|---:|---:|---:|---:|---:|
| Production | 39 | 3 | 0 | 42 | ≤47 |
| Companion | 11 | 6 | 1 | 18 | ≤20 |

TradingView 런타임 실측은 미실행이다. 직접 확인할 때 임시 복사본 맨 아래에 서로 다른 식의 단일 series plot을 Production 22개, Companion 46개 추가하면 각각 64가 된다. 예를 들어 N을 서로 다른 양의 정수 리터럴로 바꾼 `plot(close + N, color=color.white)`를 사용한다. 1개 더 추가했을 때 65가 보고되는지 확인하고 임시 복사본은 폐기한다. 운영 파일에는 추가하지 않는다.

## 확인 절차

1. 별도 차트에 각 검토본을 독립적으로 컴파일한다. Production은 표준 15분봉으로 고정한다. Companion은 두 호스트에서 1·3·5·10·15·30·45·60·120·240분과 1D를 확인한다. 지원되는 정규장·시간외·24h별로 동일한 일봉 입력과 설정에서 거래일당 한 번 진행하는지, 세 ETF와 BOATS의 실제 시각이 어떻게 표시되는지 비교한다. ETF 분할 조정 및 배당 설정, 공급 지연과 이력 시작일을 기록한다. 운영 알림은 수정하지 않는다.
2. Production의 Debug / Parity를 켜고 같은 기간을 재실행 전후 CSV로 각각 내보낸다. 조기 폐장, 휴장 전후, 3월·11월 DST 전환을 포함한다. 두 CSV 각각에서 공식일별 한 행, 종료 시각, VIX 분봉 종가와 과거 최종값, 장부와 잠금을 비교한다. 공급 범위 차이와 시세 정정을 별도로 기록한다.
3. 독립 입력 `market.csv`는 첫 공통 일봉부터 한 거래일 한 행으로 준비한다. 순서와 열 이름은 `date,leveraged_close,q_close,s_close,vix_close,cut_vix,cut_ms`다. date는 YYYY-MM-DD, vix_close는 최종 일봉, cut_vix는 실제 종료 경계 관측값이다. cut_ms는 그 경계의 epoch ms다. 마감값이 없을 때는 정확 재현 판정을 보류한다. 검증기는 내보낸 첫 공식 행부터 마지막 공식 행까지 대조한다. 요청한 기간의 양 끝이 실제로 포함됐는지도 확인한다.
4. 별도 시험 환경에서 동일일 반복 틱, 확정 직후 반대 방향 급변, VIX 사후 정정, 분봉 지연·누락을 재현한다. Preview 대상일이 전환되고, Official이 고정되며, R4 해제와 추가 매수가 같은 날 한 번만 통지되는지 확인한다. 실제 알림 생성과 운영 전환에는 별도 승인이 필요하다.

## 공개 저장소 검증 실행

공개 저장소에는 검증 코드와 비트마스크 규격만 포함한다. 비공개 동결 기준 데이터와 연구 결과는 포함하지 않는다. 공개 검증기는 두 Pine 파일의 공통 코드, 고정 계산부 해시, 정적 Plot 예산 및 일부 스칼라 조건을 확인하며, 독립 시장 입력과 실제 TradingView CSV를 함께 제공하면 날짜별 계산과 53개 필드를 대조한다. 개인 연구 저장소의 전체 Long/Actual 기준 검증과는 구분한다. 실제 플랫폼 컴파일 및 실시간 동작을 검증하는 도구는 아니다.

저장소 루트에서 Python 3과 numpy, pandas를 사용한다.

```sh
python -m pip install numpy pandas
python tradingview/verification/verify_dd4d76_close.py
python tradingview/verification/verify_dd4d76_close.py \
  --market market.csv --tv production.csv --decoded restored.csv
```

Basic 초기화 옵션을 사용한 경우 위 두 번째 명령에 `--basic`을 추가한다. 해당 옵션에서만 2026-09-21 이전의 cut_vix와 cut_ms를 비울 수 있다. 검증 모드 및 실제 최초 유효 일봉을 맞춘다. `verification/verify_dd4d76.py`와 `verification/tools/verify_production_pinescript_export.py`는 계산·CSV 비교용 지원 모듈이며 첫 번째 명령의 진입점은 `verify_dd4d76_close.py`다.
