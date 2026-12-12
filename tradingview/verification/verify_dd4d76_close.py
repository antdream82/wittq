"""Portable static and CSV verifier for the TQQQ-close Pine scripts.
No TradingView execution is simulated. Private frozen-reference replay is not bundled.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import tempfile
from types import SimpleNamespace

import numpy as np
import pandas as pd
import verify_dd4d76 as old

BASE_SCALAR_SHA256 = 'a16e04f1e9e457aabaf8010c08f5196c2baebfeb31fa4ca452267516561311e9'
PINE = Path(__file__).resolve().parent.parent
old.SRC = PINE / 'tqqq_dd4d76_close_production_signal.pine'
old.COMP = PINE / 'tqqq_dd4d76_close_companion_display.pine'
BITS = 'volRisk spyRisk panic vixLock hard releasing latch cheap eligible active rawActive confirmed gate lifted blocked deferred locked catchFill stopped'.split()
VERSION = 1 << 22
EXACT_FROM = '2026-09-21'
ALIAS = {'target': ('Official confirmed target', 1), 'base': ('D-base target exposure', 1),
         'applied': ('Applied %', 100), 'exposure': ('Marked exposure %', 100)}


def decode(frame):
    """Strictly restore the previous Production CSV schema on canonical rows."""
    def get(key):
        return frame[old.legacy.resolve_column(list(frame), key)]

    raw = pd.to_numeric(get('parity_flags_v1'), errors='raise')
    day = pd.to_numeric(get('parity_day'), errors='raise')
    use = raw.notna()
    if not use.any() or not use.equals(day.notna()):
        raise ValueError('Missing mask or day. Export Production with Debug / Parity enabled')
    raw = raw[use]
    if not (raw.between(VERSION, VERSION + (1 << len(BITS)) - 1) & raw.mod(1).eq(0)).all():
        raise ValueError('Invalid mask version, reserved bits or fractional value')
    bits = raw.astype('int64')
    if day[use].duplicated().any() or not day[use].is_monotonic_increasing:
        raise ValueError('Official keys must be strictly increasing')
    out = pd.DataFrame({'time': get('time')[use], 'debug_canonical_tqqq_row': 1})
    def number(key):
        return pd.to_numeric(get(key)[use], errors='raise')
    for key, field in old.COLUMNS.items():
        if field in BITS:
            value = bits // (1 << BITS.index(field)) % 2
        elif field in ALIAS:
            name, scale = ALIAS[field]
            value = number(name) / scale
        elif field == '1':
            value = 1
        elif field == 'price/sma':
            value = number('parity_price') / number('parity_contrarian_sma')
        else:
            value = number('parity_' + key)
        out['parity_' + key] = value
    if not (out.parity_exit_code.eq(2) == (bits // (1 << BITS.index('stopped')) % 2).eq(1)).all():
        raise ValueError('CT1 stop / exit inconsistency')
    return out


def encode(d):
    source = old.export_view(d)
    frame = pd.DataFrame({'time': source.time})
    frame['parity_flags_v1'] = VERSION + sum(d[f].astype('int64') * (1 << i) for i, f in enumerate(BITS))
    for key, field in old.COLUMNS.items():
        if field in ALIAS:
            title, scale = ALIAS[field]
            frame[title] = source['parity_' + key] * scale
        elif field not in BITS + ['1', 'price/sma']:
            frame['parity_' + key] = source['parity_' + key]
    return frame


def compare(d, packed):
    with tempfile.TemporaryDirectory() as tmp:
        raw, restored = Path(tmp)/'packed.csv', Path(tmp)/'decoded.csv'
        packed.to_csv(raw, index=False)
        decoded = decode(pd.read_csv(raw, float_precision='round_trip'))
        decoded.to_csv(restored, index=False)
        return old.compare_export(d, restored)


def roundtrip(d):
    packed = encode(d)
    # Exercise ignore rows and TradingView's prefixed column names as well.
    blank = packed.iloc[:1].copy()
    blank[['parity_flags_v1', 'parity_day']] = np.nan
    sample = pd.concat([blank, packed], ignore_index=True)
    result = compare(d, sample.rename(columns=lambda k: 'Production: ' + k if k != 'time' else k))
    for bad in (-1, 0, VERSION + .5, VERSION * 2, VERSION + (1 << 19), np.nan):
        corrupt = packed.copy()
        corrupt['parity_flags_v1'] = corrupt.parity_flags_v1.astype(float)
        corrupt.iloc[0, corrupt.columns.get_loc('parity_flags_v1')] = bad
        try:
            decode(corrupt)
        except ValueError:
            continue
        raise AssertionError(bad)
    for key in ('parity_cash', 'parity_flags_v1'):
        wrong = packed.copy()
        wrong.iloc[0, wrong.columns.get_loc(key)] += 1
        try:
            compare(d, wrong)
        except ValueError:
            continue
        raise AssertionError(key)
    for i in range(len(BITS)):
        row = packed.iloc[:1].copy()
        row['parity_flags_v1'] = VERSION + (1 << i)
        row['parity_exit_code'] = 2 if BITS[i] == 'stopped' else 0
        decoded = decode(row)
        for key, field in old.COLUMNS.items():
            if field in BITS:
                assert decoded['parity_' + key].iloc[0] == (BITS[i] == field)
    return result


def audit(source, prod):
    # Fail closed on any unsupported plot family or series color. This counts
    # arguments, not visibility. plotshape uses const style, color and no text.
    text = re.sub(r'//[^\n]*', '', source)
    calls = re.findall(r'\b(plot\w*|alertcondition|fill|barcolor|bgcolor)\s*\(', text)
    count = {}
    for line in text.splitlines():
        if not re.match(r'^(plot\w*|alertcondition|fill|barcolor|bgcolor)\(', line):
            continue
        name = line.split('(')[0]
        assert line.endswith(')') and name in ('plot', 'plotshape', 'bgcolor')
        if name == 'plot':
            assert re.search(r'\),?$', line)
            assert re.match(r'^plot\([^,]+, "[^"]+"(?:, (?:color=color\.\w+|linewidth=\d+|style=plot\.\w+|display=[^,]+|force_overlay=true))*\)$', line), line
        elif name == 'plotshape':
            assert re.match(r'^plotshape\([^,]+, "[^"]+", shape\.\w+, location\.\w+, color\.\w+, size=size\.\w+(, force_overlay=true)?\)$', line), line
        else:
            assert line.startswith('bgcolor(showContrarianBackground and b.active ? color.new(')
        count[name] = count.get(name, 0) + 1
    assert sum(count.values()) == len(calls) <= (47 if prod else 20)
    assert re.findall(r'flags \+= b\.(\w+) \? (\d+) : 0', text) == [(k, str(1 << i)) for i, k in enumerate(BITS)]
    assert f'int flags = {VERSION}' in text
    if prod:
        for key, field in old.COLUMNS.items():
            if field in ALIAS:
                assert f'"{ALIAS[field][0]}"' in text
            elif field not in BITS + ['1', 'price/sma']:
                assert f'? b.{field} : na, "parity_{key}"' in text
    assert 'lookahead_on' not in text and 'request.security_lower_tf(symVIX, "15"' in text
    assert 'array.indexof(ends, time_close)' in text and 'w.day == f_next(official.day)' in text
    assert 'session.regular' in text and 'session.extended' in text
    assert 'syminfo.session' in text and 'hostNewer' not in text
    assert 'if take and warm[1] and n >= 211' in text and 'if take and not warm and n >= 210' in text
    assert 'saved := f_step(saved, d[1], tc[1], vx1, vx2[1],' in text
    assert 'int historyBars = light ? 1350 : 1850' in text
    assert 'timestamp("UTC", 2026, 9, 21, 0, 0)' in text
    assert 'syminfo.prefix == "BATS"' in text if not prod else 'timeframe.multiplier != 15' in text
    for symbol in ('TQQQ','QQQ','SPY'):
        assert f'f_quote(sym{symbol}, "BOATS:{symbol}", clockMs)' in text
        assert f'ticker.modify(sym{symbol}, session.regular, adjustment.splits)' in text
        assert f'f_mixed(sym{symbol},' in text
    assert 'ticker.modify(etf, priceSession, adjustment.splits)' in text
    assert 'ticker.modify(night, adjustment=adjustment.splits)' in text
    assert 'bool live = not splitSync and' in text and 'SPLIT SYNC' in text
    assert 'if hasFrame and not dailyConflict' in text and 'bool vCanNotify = f_vixAlerts(vStatus)' in text
    assert 'timeframe.isdaily' in text and 'timeframe.isminutes' in text
    assert 'not barstate.isrealtime or na(sourceAt)' in text
    assert ('alert(' in text) == prod
    if prod:
        assert 'if vCanNotify and not lastOnly and candidate.target != previewSent' in text
        assert 'b.day != notifiedDay' in text and 'b.lifted or b.pending == 2' in text
    return {**count, 'plot_counts': len(calls)}


def replay(m, decision):
    # Only today's numerator changes. The denominator always comes from the
    # final-market input keyed by the second preceding equity session.
    inputs = old.inputs(m)
    inputs['vx'] = decision
    book = SimpleNamespace(**old.defaults)
    rows = []
    for row in inputs.iloc[209:].itertuples(index=False, name=None):
        book = old.step(book, *[None if pd.isna(x) else x for x in row])
        rows.append(vars(book))
    return pd.DataFrame(rows, index=m.date.iloc[209:].tolist())


def compile_helpers(text):
    """Translate only scalar calendar, volatility and virtual-row functions."""
    import ast
    import datetime as dt
    from zoneinfo import ZoneInfo

    def stamp(zone, y, m, d, h, minute):
        return int(dt.datetime(y, m, d, h, minute, tzinfo=ZoneInfo(zone)).timestamp() * 1000)

    def utc(ms, zone):
        return dt.datetime.fromtimestamp(ms/1000, ZoneInfo(zone))

    names = ['f_observed', 'f_goodFriday', 'f_session', 'f_next', 'f_end', 'f_rv', 'f_append', 'f_units', 'f_changedBasis', 'f_vixAlerts']
    scope = dict(DAY=86400000, NY='America/New_York', timestamp=stamp,
                 year=lambda t, z: utc(t,z).year, month=lambda t,z: utc(t,z).month,
                 dayofmonth=lambda t,z: utc(t,z).day, dow=lambda t,z: (utc(t,z).weekday()+1)%7+1,
                 f_step=lambda p,*args: args, sqrt=np.sqrt, abs=abs, log=np.log, max=max, int=int, range=range)
    code = []
    for fn in names:
        part = text.split('\n'+fn+'(', 1)[1].split('\n\n')[0]
        params, body = part.split(') =>\n')
        code.append('def '+fn+'('+re.sub(r'\b(int|float|string|Book|Window) ', '', params)+'):')
        lines = body.splitlines()
        for i, line in enumerate(lines):
            line = re.sub(r'^    (?:float|int|bool) ', '    ', line).replace(':=', '=')
            line = line.replace('for i = 1 to 10','for i in range(10):')
            if line.strip().startswith('if '):
                line += ':'
            line = line.replace('dayofweek(', 'dow(').replace('math.', '')
            for j, day in enumerate('sunday monday tuesday wednesday thursday friday saturday'.split(),1):
                line = line.replace('dayofweek.'+day,str(j))
            line = line.replace('w == 7 ? -DAY : w == 1 ? DAY : 0', '-DAY if w == 7 else DAY if w == 1 else 0')
            line = line.replace('early ? 13 : 16', '13 if early else 16')
            line = line.replace('loss == 0 ? 100.0 :', '100.0 if loss == 0 else')
            code.append(('    return ' + line.strip()) if i == len(lines)-1 else line)
    tree = ast.parse('\n'.join(code))
    for node in ast.walk(tree):
        if isinstance(node, ast.Call) and (not isinstance(node.func, ast.Name)
                or node.func.id not in set(scope).union(names)):
            raise ValueError('unexpected scalar call')
        if isinstance(node, ast.Attribute) and (not isinstance(node.value, ast.Name)
                or node.value.id != 'w' or node.attr.startswith('_')):
            raise ValueError('unexpected attribute')
        if isinstance(node, (ast.Import, ast.ImportFrom)):
            raise ValueError('unexpected import')
    scope['__builtins__'] = {}
    exec(compile(tree, '<Pine scalar helpers>', 'exec'), scope)
    return SimpleNamespace(**{k:scope[k] for k in names})


def calendar_test(m, f):
    days = [int(pd.Timestamp(s,tz='UTC').timestamp()*1000) for s in m.date if s >= '2010-02-11']
    assert all(f.f_session(d) for d in days)
    assert all(f.f_next(a) == b for a,b in zip(days,days[1:]))
    for day, close in [('2026-03-06','21:00'),('2026-03-09','20:00'),('2026-10-30','20:00'),
                       ('2026-11-02','21:00'),('2026-11-27','18:00'),('2025-07-03','17:00'),
                       ('2026-12-24','18:00')]:
        assert f.f_end(int(pd.Timestamp(day,tz='UTC').timestamp()*1000)) == int(pd.Timestamp(day+' '+close,tz='UTC').timestamp()*1000)
    return len(days)


def virtual_test(m, f):
    # Independently compare append-one statistics to a full recomputation.
    x = m.leveraged_close
    q = m.q_close
    r = x.pct_change()
    disp = x / x.rolling(200).mean() * 100
    def wild(v):
        v = v.copy()
        v.iloc[14] = v.iloc[1:15].mean()
        return v.iloc[14:].ewm(alpha=1/14, adjust=False).mean().iloc[-1]
    g, l = wild(q.diff().clip(lower=0)), wild(-q.diff().clip(upper=0))
    book = SimpleNamespace(**old.run(m).iloc[-1].to_dict())
    before = vars(book).copy()
    args = list(old.inputs(m).iloc[-1])
    args[2:4] = [45.9, 35.4]
    unlocked = SimpleNamespace(**{**before, 'vixLock': False, 'calm': 0})
    cut = old.step(unlocked, *args)
    assert not cut.gate and not cut.vixLock
    args[2] = 46.1
    late = old.step(unlocked, *args)
    assert late.gate and late.vixLock and not cut.vixLock
    args[2:4] = [59.8, 46.1]
    assert not old.step(cut, *args).gate
    args[3] = 45.9
    assert old.step(cut, *args).gate
    for mult in (.5, 1.5, .99, 1.01, .5):
        last = m.iloc[-1].copy()
        last.date = str((pd.Timestamp(last.date) + pd.offsets.BDay(1)).date())
        last[['leveraged_close','q_close','s_close']] *= mult
        last.vix_close = 45.9 if mult > 1 else 46.1
        inp = old.inputs(pd.concat([m, last.to_frame().T.astype(m.dtypes)], ignore_index=True)).iloc[-1]
        px, qq, spy = last.leveraged_close, last.q_close, last.s_close
        w = SimpleNamespace(t=x.iloc[-1], q=q.iloc[-1], gain=g, loss=l, q2=q.tail(2).sum(),
            q160=q.tail(160).sum(), t129=x.tail(129).sum(), t199=x.tail(199).sum(), t209=x.tail(209).sum(),
            sp199=m.s_close.tail(199).sum(), r19=r.tail(19).sum(), rr19=(r.tail(19)**2).sum(),
            r39=r.tail(39).sum(), rr39=(r.tail(39)**2).sum(), centered=disp.tail(44) @ np.arange(-22,22))
        values = f.f_append(book, w, inp.stamp, px, qq, spy, last.vix_close, m.vix_close.iloc[-2])
        np.testing.assert_allclose(values, inp.values, rtol=1e-11, atol=1e-11)
        preview = old.step(book, *values)
        ref = old.step(book, *inp)
        assert all(getattr(preview,k) == getattr(ref,k) for k in old.FIELDS)
        assert vars(book) == before


def split_test(m, f):
    """Replay an equally adjusted history on reload, without using host OHLC."""
    assert [f.f_vixAlerts(k) for k in ('ASOF','CLOSED','LAST','NO DATA')] == [True, True, False, False]
    assert not f.f_changedBasis(100, 100.1) and f.f_changedBasis(100, 50)
    assert f.f_units(50, 100, 1)  # a crash without a corporate action
    for ratio in (2, .25):
        assert f.f_units(101/ratio, 100/ratio, ratio)
        assert not f.f_units(101/ratio, 100, ratio)
        assert not f.f_units(100/ratio, 100/ratio, 0)
    ref = old.run(m)
    for col, ratio in [('leveraged_close', 2), ('leveraged_close', .25), ('q_close', 2), ('s_close', 2)]:
        scaled = m.copy()
        scaled[col] /= ratio
        result = old.run(scaled)
        for k in ('target','base','applied','runner','gate','locked','vixLock','active','pending','streak',
                  'cash','equity','exposure','fee','qty','fillQty','price','sma','campaign','anchor','releasePrice','mark','avg'):
            factor = 1
            if col == 'leveraged_close':
                if k in ('qty','fillQty'):
                    factor = ratio
                if k in ('price','sma','campaign','anchor','releasePrice','mark','avg'):
                    factor = 1 / ratio
            np.testing.assert_allclose(result[k].astype(float), ref[k].astype(float) * factor, rtol=1e-12,
                                       atol=1e-10, equal_nan=True, err_msg=f'{col} {ratio} {k}')
    return dict(replays=4, rows_each=len(ref), vix_statuses=4)


def decisions(m, basic):
    # Final VIX may initialize the prefix only. Never substitute a missing
    # intraday observation after the fixed transition.
    warm = m.date.lt(EXACT_FROM) & basic
    decision = m.cut_vix.where(~warm, m.vix_close)
    if not np.isfinite(decision).all() or not decision.gt(0).all():
        raise ValueError('Missing or invalid VIX cutoff')
    return decision


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--basic', action='store_true', help='matches Basic daily warmup option only')
    parser.add_argument('--tv', type=Path)
    parser.add_argument('--market', type=Path, help='exact daily warmup plus independently timestamped cut_vix and cut_ms')
    parser.add_argument('--decoded', type=Path)
    args = parser.parse_args()
    if bool(args.tv) != bool(args.market):
        parser.error('--market and --tv must be provided together')
    a, b = old.SRC.read_text(), old.COMP.read_text()
    scalar = lambda t: t[t.index('type Book\n'):t.index('\n    s\n')+7]
    shared = old.region(a)
    assert shared.startswith(old.ID) and shared == old.region(b)
    assert scalar(a) == scalar(b)
    assert hashlib.sha256(scalar(a).encode()).hexdigest() == BASE_SCALAR_SHA256
    old.step, old.defaults = old.compile_step(shared)
    result = {'shared_sha256':hashlib.sha256(shared.encode()).hexdigest(),
              'production_static':audit(a, True), 'companion_static':audit(b, False),
              'TradingView':'NOT RUN', 'frozen_reference':'NOT PROVIDED (private research data)',
              'bits':BITS}
    helpers = compile_helpers(a)
    assert [helpers.f_vixAlerts(k) for k in ('ASOF','CLOSED','LAST','NO DATA')] == [True, True, False, False]
    assert helpers.f_units(50, 50, 2) and not helpers.f_units(50, 100, 2)
    if args.tv:
        if not args.market:
            parser.error('Independent cutoff market data required for TradingView parity')
        m = pd.read_csv(args.market, float_precision='round_trip')
        stamps = [int(pd.Timestamp(d, tz='UTC').timestamp()*1000) for d in m.date]
        decision = decisions(m, args.basic)
        warm = m.date.lt(EXACT_FROM) & args.basic
        if (not all(helpers.f_session(d) for d in stamps)
                or any(helpers.f_next(a) != b for a,b in zip(stamps,stamps[1:]))
                or any(not warm[i] and m.cut_ms[i] != helpers.f_end(t) for i,t in enumerate(stamps))):
            raise ValueError('Missing equity session or incorrect cutoff timestamp')
        prices = m[['leveraged_close','q_close','s_close','vix_close']]
        if not np.isfinite(prices).all().all() or not (prices > 0).all().all():
            raise ValueError('Missing or invalid market inputs')
        df = replay(m, decision)
        result["input_csv_roundtrip"] = roundtrip(df)
        raw = pd.read_csv(args.tv, float_precision='round_trip')
        restored = decode(raw)
        if args.decoded:
            restored.to_csv(args.decoded, index=False)
        days = pd.to_datetime(restored.parity_day, unit='ms', utc=True).dt.strftime('%Y-%m-%d')
        if args.basic and days.min() < EXACT_FROM:
            raise ValueError('A daily-VIX warmup row was exported as Official')
        expected = df.loc[days.iloc[0]:days.iloc[-1]]
        m['vx2'] = m.vix_close.shift(2)
        checks = m.set_index('date').loc[days]
        for k, field in [('debug_decision_at','cut_ms'), ('debug_regular_qqq','q_close'),
                         ('debug_regular_spy','s_close'), ('debug_vix_two_final','vx2')]:
            actual = raw.loc[restored.index, old.legacy.resolve_column(list(raw), k)]
            np.testing.assert_allclose(actual, checks[field], rtol=0, atol=1e-8)
        # Existing bridge numbers rows from 210. Check the real offset first.
        assert (restored.parity_rows.to_numpy() == np.arange(len(expected))+210+df.index.get_loc(days.iloc[0])).all()
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/'normalized.csv'
            restored['parity_rows'] -= df.index.get_loc(days.iloc[0])
            restored.to_csv(path,index=False)
            result['user_export'] = old.compare_export(expected, path)
    print(json.dumps(result, indent=2))

if __name__ == '__main__':
    main()
