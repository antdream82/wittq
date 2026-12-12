"""Check the unified Pine wrapper, unchanged calculation engine and CSV contract.

Run from either the research repository or the public tradingview/verification
directory. --frozen requires the private research reference data. This does
not compile Pine, simulate TradingView bar merging or test live alerts.
"""
import argparse
import hashlib
import json
import re
from pathlib import Path
from types import SimpleNamespace

import verify_dd4d76_close as close

old = close.old
HERE = Path(__file__).resolve().parent
PINE = HERE if (HERE / 'tqqq_dd4d76.pine').is_file() else HERE.parent
PROD = PINE / 'tqqq_dd4d76_close_production_signal.pine'
COMP = PINE / 'tqqq_dd4d76_close_companion_display.pine'
UNIFIED = PINE / 'tqqq_dd4d76.pine'


def calls(text, name):
    return [line for line in text.splitlines() if line.startswith(name + '(')]


def expressions(text, name):
    return re.search(r'^bool ' + name + r' = (.*)$', text, re.M).group(1)


def host_test(text):
    # Evaluate only the actual four boolean expressions, not a Pine runtime.
    fields = ('supportedHost', 'alertHost', 'alertsAllowed', 'csvMode')
    expr = {k: compile(expressions(text, k), '<host guard>', 'eval') for k in fields}
    cases = 0
    for prefix in ('NASDAQ', 'BATS', 'NASDAQ_DLY', 'CBOE'):
        for kind, n in [('minutes', n) for n in (1, 3, 5, 10, 15, 30, 45, 60, 120, 240)] + [('daily', 1), ('daily', 2), ('weekly', 1)]:
            for symbol in ('TQQQ', 'QQQ'):
                for standard in (True, False):
                    for input_symbol in ('NASDAQ:TQQQ', 'BATS:TQQQ'):
                        for enabled in (True, False):
                            for debug in (True, False):
                                host = f'{prefix}:{symbol}'
                                scope = dict(
                                    chart=SimpleNamespace(is_standard=standard),
                                    timeframe=SimpleNamespace(isminutes=kind == 'minutes',
                                                              isdaily=kind == 'daily', multiplier=n),
                                    syminfo=SimpleNamespace(prefix=prefix, ticker=symbol, tickerid=host),
                                    ticker=SimpleNamespace(standard=lambda s: s), symTQQQ=input_symbol,
                                    enableAlerts=enabled, debugParityMode=debug,
                                )
                                for k in fields:
                                    scope[k] = eval(expr[k], {'__builtins__': {}}, scope)
                                supported = standard and symbol == 'TQQQ' and prefix in ('NASDAQ', 'BATS', 'NASDAQ_DLY') and (kind == 'minutes' or (kind, n) == ('daily', 1))
                                authorized = supported and prefix == 'NASDAQ' and (kind, n) == ('minutes', 15) and input_symbol == 'NASDAQ:TQQQ'
                                assert scope['supportedHost'] == supported
                                assert scope['alertHost'] == authorized
                                assert scope['alertsAllowed'] == (authorized and enabled)
                                assert scope['csvMode'] == (authorized and debug)
                                cases += 1
    assert 'if barstate.isfirst and not supportedHost' in text
    assert 'enableAlerts = input.bool(false,' in text
    return cases


def audit():
    p, c, u = (path.read_text() for path in (PROD, COMP, UNIFIED))
    assert old.region(p) == old.region(c)
    # Reverse only the reviewed transport/diagnostic changes before comparing.
    # Restore the previous optional profile solely for source-level regression.
    normalized = u.replace(
        '// All plans use the same daily-VIX bootstrap and exact-cutover contract.',
        '// Optional limited-history profile. Set identically on both indicators.', 1)
    normalized = normalized.replace(
        'int exactFrom = timestamp("UTC", 2026, 9, 21, 0, 0)\nconst int historyBars = 1350',
        'bool light = input.bool(false, "Basic · daily VIX warmup before 2026-09-21 UTC")\n'
        'int exactFrom = light ? timestamp("UTC", 2026, 9, 21, 0, 0) : 0\n'
        'int historyBars = light ? 1350 : 1850', 1)
    normalized = normalized.replace('calc_bars_count=75000)', 'calc_bars_count=light ? 75000 : 100000)', 1)
    normalized = normalized.replace('bool live = not splitSync and barstate.islast and', 'bool live = not splitSync and (barstate.islast or (not light and not na(tStart) and not na(qStart) and not na(sStart))) and', 1)
    # Visual metadata is computed alongside the existing replay, never used to
    # mutate its account, dates, eligibility, official state or alerts.
    for tag in ('VISUAL HISTORY FIELDS', 'VISUAL HISTORY LOCALS', 'VISUAL HISTORY SNAPSHOT'):
        normalized, removed = re.subn(r'(?m)^ +// BEGIN ' + tag + r'\n.*?^ +// END ' + tag + r'\n', '', normalized, count=1, flags=re.S | re.M)
        assert removed == 1
    for line in ('        histBefore := saved.target\n', '        exactBefore := saved.target\n',
                 'varip float chartPriorTarget = na\n',
                 '        chartPriorTarget := resume ? official.target : readyFrame.exactBefore\n'):
        assert line in normalized
        normalized = normalized.replace(line, '', 1)
    normalized = normalized.replace(', histDay, histOpen, histEnd, histLow, histHigh, histBefore, histBook, histDenom, exactBefore, take ? sma130 : na)', ')', 1)
    a = normalized.index('    int rawRows\n', normalized.index('type Frame\n'))
    z = normalized.index('\nf_rv(', a)
    normalized = normalized[:a] + normalized[z:]
    normalized = normalized.replace('    int intrabars = 0\n', '', 1)
    normalized = normalized.replace('        intrabars := array.size(ends)\n', '', 1)
    a = normalized.index('    var int rawRows = 0', normalized.index('f_daily() =>'))
    z = normalized.index('    if take\n', a)
    normalized = normalized[:a] + '    bool take = aligned and (warm or cut > 0) and (na(priorDay) or f_next(priorDay) == d)\n' + normalized[z:]
    normalized = normalized.replace(', rawRows, eligibleRows, alignedRows, rawFirst, firstDay, priorDay, firstGap, gapReason, why, intrabars, qDay, spDay, qEnd, spEnd, vx1, vx2)', ')', 1)
    normalized = normalized.replace('price > 0 and not na(start) and start <= asof and (na(boundary) or start >= boundary) ? price : regular', 'price > 0 and start >= boundary and start <= asof ? price : regular', 1)
    normalized = normalized.replace('lookahead=barmerge.lookahead_off, calc_bars_count=historyBars + 10)\n    float ratio = f_split(etf)', 'lookahead=barmerge.lookahead_off, calc_bars_count=5)\n    float ratio = f_split(etf)', 1)
    assert old.region(normalized) == old.region(p)
    assert 'calc_bars_count=5)' not in u
    assert not re.search(r'\blight\b|Basic', u)
    assert 'int exactFrom = timestamp("UTC", 2026, 9, 21, 0, 0)' in u
    assert 'const int historyBars = 1350' in u
    assert 'calc_bars_count=75000)' in u
    assert 'bool live = not splitSync and barstate.islast and' in u
    assert 'bool warm = d < exactFrom' in u
    assert 'bool available = aligned and (warm or cut > 0)' in u
    assert 'overlay=true' in u and 'showTargetPane' not in u
    assert 'DIAG first gap' in u and 'DIAG current' in u
    assert old.region(u).startswith(old.ID)
    close.audit(p, True)
    close.audit(c, False)
    # All Production numeric plots keep the exact expression, title, precision
    # and constant styling, except for visibility and the supported-host CSV gate.
    expected = []
    for line in calls(p, 'plot'):
        line = line.replace('debugParityMode and canonicalRow', 'csvMode and canonicalRow')
        line = line.replace('plot(debugMode and ', 'plot(csvMode and ')
        if 'display=' not in line:
            line = line[:-1] + ', display=display.data_window)'
        expected.append(line)
    actual = calls(u, 'plot')
    extra = [
        'plot(showSMA130 and not splitSync ? chartSma : na, "SMA130", color=color.blue, linewidth=2, force_overlay=true)',
        'plot(b.mature ? b.retYear * 100 : na, "performance_1y_pct", display=display.data_window)',
        'plot(b.mature ? b.retQuarter * 100 : na, "performance_3m_pct", display=display.data_window)',
    ]
    assert sorted(actual) == sorted(expected + extra)
    markers = calls(u, 'plotshape')
    assert not markers
    # Both display lanes must share one classifier and one tooltip builder.
    assert u.count('f_markerInfo(') == 3
    assert u.count('f_markerTooltip(') == 3
    assert 'f_markerInfo(hb, readyFrame.histBefore, byFill)' in u
    assert 'f_markerInfo(b, chartPriorTarget, byFill)' in u
    assert 'f_markerTooltip(hb, readyFrame.histBefore, readyFrame.histDenom, byFill, true, markText)' in u
    assert 'f_markerTooltip(b, chartPriorTarget, decisionDenom, byFill, false, markText)' in u
    classifier = u[u.index('f_markerInfo(Book'):u.index('f_markerTooltip(Book')]
    assert 'bool buyMark = side > 0 and not ctEntryMark and not catchMark' in classifier
    assert 'bool sellMark = side < 0 and not ctExitMark and not ctStopMark' in classifier
    assert 'bool visible = buyMark or sellMark or ctEntryMark or ctExitMark or ctStopMark or catchMark' in classifier
    assert 'bool up = buyMark or ctEntryMark or catchMark' in classifier
    assert 'ctEntryMark ? "CT BUY" : ctStopMark ? "CT STOP" : ctExitMark ? "CT EXIT" : catchMark ? "R4 ADD" : up ? "BUY" : "SELL"' in classifier
    assert 'label.new(bar_index, na, markText, xloc=xloc.bar_index, yloc=up ? yloc.belowbar : yloc.abovebar, color=markColor, style=up ? label.style_label_up : label.style_label_down, textcolor=color.white, size=size.normal, tooltip=tip, force_overlay=true)' in u
    assert 'varip label' not in u
    tooltip = u[u.index('f_markerTooltip(Book'):u.index('bool byFill = markerMode')]
    for tooltip_field in ('f_pct(beforeTarget)', 'f_pct(b.target)', 'f_reason(b.reason)',
                          'b.fillQty', 'b.fillPrice', 'b.rv20 * 100', 'b.rv40 * 100',
                          'str.tostring(denom, "#.##")', 'b.locked', 'if reconstructed'):
        assert tooltip_field in tooltip
    assert 'const color buyColor = color.rgb(0, 105, 230)' in u
    assert 'const color sellColor = color.rgb(151, 32, 177)' in u
    assert 'showHistoricalMarkers = input.bool(true,' in u
    assert 'markerMode = input.string("Target change",' in u
    assert 'barstate.ishistory and hasFrame' in u
    assert 'hd < exactFrom and (na(lastHistMarkDay) or hd > lastHistMarkDay)' in u
    assert 'histDenom := vx2[1]' in u
    assert 'histBook := saved.copy()' in u
    assert 'string markText = histText + "*"' in u
    assert 'VIX 최종 일봉 기준 사후 복원 · 당시 Official 아님' in tooltip
    assert u.count('label.new(') == 2 and 'max_labels_count=500' in u
    assert 'bool markRow = showTransitionMarkers and publish' in u
    assert 'f_markerSide(beforeTarget, b.target, b.fillQty, byFill)' in classifier
    assert 'float chartSma = hasFrame and readyFrame.win.day < exactFrom ? readyFrame.chartSma : b.sma' in u
    assert calls(u, 'bgcolor') == calls(c, 'bgcolor')
    stripped = re.sub(r'//[^\n]*', '', u)
    count = len(re.findall(r'\b(plot\w*|alertcondition|fill|barcolor|bgcolor)\s*\(', stripped))
    assert count == len(actual) + len(markers) + len(calls(u, 'bgcolor')) == 43 <= 50
    assert re.findall(r'flags \+= b\.(\w+) \? (\d+) : 0', u) == [(k, str(1 << i)) for i, k in enumerate(close.BITS)]
    assert 'int flags = 4194304' in u
    # The two alert paths may differ from Production only in the master gate.
    def alerts(t):
        return t.split('// Separate channels', 1)[1].split('// CSV schema', 1)[0]
    assert alerts(u).replace('if alertsAllowed and barstate.isrealtime', 'if barstate.isrealtime') == alerts(p)
    assert len(re.findall(r'\balert\(', stripped)) == 2
    assert len(re.findall(r'\brequest\.\w+\(', stripped)) == len(re.findall(r'\brequest\.\w+\(', re.sub(r'//[^\n]*', '', p)))
    return dict(
        shared_sha256=hashlib.sha256(old.region(u).encode()).hexdigest(),
        original_shared_sha256=hashlib.sha256(old.region(p).encode()).hexdigest(),
        unified_sha256=hashlib.sha256(UNIFIED.read_bytes()).hexdigest(),
        plot_count_static=count, plot=len(actual), plotshape=len(markers),
        bgcolor=len(calls(u, 'bgcolor')), plot_headroom=64-count,
        host_guard_cases=host_test(u), csv_schema_fields=len(old.COLUMNS),
        original_production_plot_expressions_preserved=True,
        reviewed_transport_changes_only=True,
        fixed_daily_bootstrap_all_plans=True,
        historical_reconstruction_display_only=True,
        high_contrast_marker_labels=True,
        official_marker_tooltips=True,
        common_historical_official_classifier_and_tooltips=True,
        alert_logic_preserved_with_host_and_opt_in_gate=True,
        TradingView='NOT RUN',
    )


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--frozen', action='store_true', help='requires private frozen research references')
    args = parser.parse_args()
    result = audit()
    if args.frozen:
        market = old.load()
        # Replay the actual unified source, not a hand-written parallel engine.
        old.step, old.defaults = old.compile_step(old.region(UNIFIED.read_text()))
        for mode in ('long', 'actual'):
            df = old.run(market, mode == 'actual')
            result[mode] = old.verify(df, mode)
            result[mode+'_csv'] = close.roundtrip(df)
        helpers = close.compile_helpers(UNIFIED.read_text())
        result['calendar_sessions'] = close.calendar_test(market, helpers)
        result['split_scalars'] = close.split_test(market.iloc[-1500:].reset_index(drop=True), helpers)
        close.virtual_test(market.iloc[-1500:].reset_index(drop=True), helpers)
        result['virtual_preview_and_vix_boundary'] = 'PASS'
    else:
        result['frozen_reference'] = 'NOT RUN (private inputs not bundled)'
    print(json.dumps(result, indent=2))


if __name__ == '__main__':
    main()
