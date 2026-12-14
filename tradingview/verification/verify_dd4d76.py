"""Offline arithmetic replay of the two Pine files, and strict TV CSV comparison.
The small Python translation below is NOT a Pine runtime or a TradingView test.
Run from repo root with PYTHONPATH=. and the project venv.
"""
from pathlib import Path
from types import SimpleNamespace
import ast, copy, hashlib, json, re, argparse, tempfile
import numpy as np
import pandas as pd
from tools import verify_production_pinescript_export as legacy

HERE = Path(__file__).resolve().parent
SRC = HERE / 'tqqq_dd4d76_production_signal.pine'
COMP = HERE / 'tqqq_dd4d76_companion_display.pine'
DATA = HERE.parents[1]/'docs/f8165_volatility_logic_v1/android_dd4d76_handoff'
ID = 'dd4d76c3ff2b7762528c0b0c08df892eeddfbf51c0ac9f6d7a979c0ff86b3ab4'
def region(text):
    return text.split('// BEGIN SHARED ')[1].split('// END SHARED')[0]

def compile_step(text):
    # Only the scalar Book and f_step subset. No chart/scheduler emulation.
    fields, body = text.split('type Book\n')[1].split('f_step(', 1)
    params, body = body.split(') =>\n', 1)
    body = body.split('\n    s\n')[0]
    initial = {k:ast.literal_eval({'true':'True','false':'False','na':'None'}.get(v,v))
               for k,v in re.findall(r'^    \w+ (\w+) = (\S+)$',fields,re.M)}
    code = ['def step('+re.sub(r'\b(Book|int|float) ','',params)+'):']
    for line in body.splitlines():
        line = line.split('//')[0].rstrip()
        if not line: continue
        line = re.sub(r'\b(float|bool|int|Book) (\w+) = ',r'\2 = ',line)
        line = line.replace('p.copy()', 'clone(p)').replace(':=','=').replace('math.','')
        line = re.sub(r'na\(([\w.]+)\)',r'(\1 is None)',line)
        for a,b in [('na','None'),('true','True'),('false','False')]:
            line = re.sub(r'\b'+a+r'\b',b,line)
        if '?' in line:
            dest,rest=line.split(' = ',1)
            test,rest=rest.split(' ? ')
            yes,no=rest.split(' : ')
            line=f'{dest} = {yes} if {test} else {no}'
        if line.lstrip().startswith(('if ','else')):
            line=line.replace('else if ','elif ')+':'
        code.append(line)
    code.append('    return s')
    tree=ast.parse('\n'.join(code))
    scope={'__builtins__':{},'min':min,'max':max,'abs':abs,'clone':copy.copy}
    for node in ast.walk(tree):
        if isinstance(node,ast.Attribute) and (not isinstance(node.value,ast.Name)
            or node.value.id not in ('s','p') or node.attr not in initial or node.attr.startswith('_')):
            raise ValueError(node.attr)
        if isinstance(node,ast.Call) and (not isinstance(node.func,ast.Name) or node.func.id not in scope):
            raise ValueError('unsupported call')
        if isinstance(node,(ast.Import,ast.ImportFrom)): raise ValueError('unsupported import')
    exec(compile(tree,'<scalar Pine proxy>','exec'),scope)
    return scope['step'], initial

def read(name):
    return pd.read_csv(DATA/(name+'.csv.gz'),float_precision='round_trip')

def inputs(m, r4_period=2):
    x=m.leveraged_close
    q=m.q_close
    ch=q.diff()
    gain,loss=ch.clip(lower=0),-ch.clip(upper=0)
    def wild(v):
        v=v.copy()
        v.iloc[14]=v.iloc[1:15].mean()
        return v.iloc[14:].ewm(alpha=1/14,adjust=False).mean()
    ret=x/x.shift(1)-1
    ma=x.rolling(200).mean()
    disp=x/ma*100
    weights=np.arange(-22,23)
    return pd.DataFrame(dict(
        stamp=pd.to_datetime(m.date).astype('datetime64[ns]').astype('int64')//1000000,
        px=x,vx=m.vix_close,vx2=m.vix_close.shift(r4_period),fast=q.rolling(3).mean(),
        slow=q.rolling(161).mean(),rsi=100-100/(1+wild(gain)/wild(loss)),
        ma=ma,heat=x.rolling(210).mean(),sma=x.rolling(130).mean(),
        spy=m.s_close/m.s_close.rolling(200).mean(),rv20=ret.rolling(20).std(ddof=0),
        rv40=ret.rolling(40).std(ddof=0),
        slope=disp.rolling(45).apply(lambda a:a@weights/(weights@weights),raw=True)),index=m.index)

def run(m,actual=False,r4_period=2):
    data=inputs(m,r4_period)
    start=209
    book=SimpleNamespace(**defaults)
    if actual:
        start=m.date.tolist().index('2010-02-11')
        data.loc[:start-1,'sma']=np.nan
        data.loc[start:,'sma']=m.leveraged_close.iloc[start:].rolling(130).mean()
        book.clearDays=book.cycle=0
        book.resetReady=False
    history=[]
    for row in data.iloc[start:].itertuples(index=False,name=None):
        args=[None if pd.isna(x) else x for x in row]
        if len(history)==300:
            prior=vars(book).copy()
            tick=step(book,*args)
            assert tick is not book and vars(book)==prior
            step(book,args[0],args[1]*.5,*args[2:])
            assert vars(book)==prior and step(book,*args)==tick
        book=step(book,*args)
        history.append(vars(book))
    df=pd.DataFrame(history,index=m.date.iloc[start:].tolist())
    return df

def compare_fields(actual,ref):
    assert list(actual.index)==list(ref.index)
    for col in ref:
        a,b=actual[col],ref[col]
        if b.dtype.kind=='f':
            ok=np.isclose(a.astype(float),b,rtol=1e-12,atol=1e-10,equal_nan=True)
        else:
            ok=a.fillna('').values==b.fillna('').values
        if not ok.all():
            i=np.where(~ok)[0][0]
            raise AssertionError((col,len(np.where(~ok)[0]),ref.index[i],a.iloc[i],b.iloc[i]))

def verify(df,mode,contrarian_exposure=100):
    ref=read(mode+'_daily_reference').set_index('date')
    fills=read(mode+'_fill_reference').set_index('fill_date')
    d=df
    blocked=d.blocked.shift(-1,fill_value=False)
    pending=d.pending.copy()
    pending.iloc[-1]=0  # no next fill present at cutoff
    raw=d.base.where(~d.rawActive,contrarian_exposure)/100
    table=pd.DataFrame(dict(close=d.price,equity=d.equity,cash=d.cash,quantity=d.qty,
        average_entry=d.avg,drawdown=1-d.equity/d.highWater,actual_exposure=d.exposure,
        raw_target=raw,adjusted_target=d.target/100,applied_target=d.applied,
        risk_active=d.gate,buy_permission=~d.gate,shadow_contrarian_active=d.rawActive,
        contrarian_active=d.active,raw_confirmation=d.streak,entry_gate_denied=False,
        blocked_buy_intent=blocked,unrealized_gross=d.qty*(d.price-d.avg),
        decision_reason=np.select([blocked,pending==2,pending==1],['buy_blocked','catchup_buy','target_change'],default=''),
        base_active=d.baseActive,episode_latched=d.latch,latch_fresh=True,selected_risk=d.hard,
        sma_ratio=d.price/d.sma,raw_entry=d.eligible,confirmed=d.confirmed,active=d.active,
        confirmation=d.streak,denied=False,implemented=d.mark.notna(),retry_locked=d.locked,
        risk_episode=d.cycle,exit_reason=d.exitCode.map({0:'',1:'normal',2:'stop'}),
        hard_risk=d.hard,vol_risk=d.volRisk,spy_risk=d.spyRisk,
        runner_status=d.runner.map({0:'INACTIVE',1:'TRIGGER_CONFIRMING',2:'RUNNER'}),
        release_status=np.where(d.releasing,'PENDING','INACTIVE'),target_pos=d.base,
        episode_started=d.started,vix_panic_sell=d.panic,hard_vix_zero=d.vixLock,
        volatility=d.rv20,intervention=blocked|(d.target/100!=raw)|(d.rawActive!=d.active),
        vix_lock=d.vixLock,engine_target=d.base))
    compare_fields(table,ref)
    i=pd.Series(np.arange(len(d)),index=d.index)
    trades=pd.DataFrame(dict(decision_date=d.index.to_series().shift(),decision_row=i-1,
        fill_row=i,from_applied_target=d.applied.shift(),to_target=d.applied,mark=d.price,
        equity_before=d.before,reason=np.where(d.catchFill,'catchup_buy','target_change'),
        type=np.where(d.fillQty>0,'entry_long','close_long'),qty=d.fillQty,price=d.fillPrice,
        pnl_gross=d.gross,fee=d.fee,avg_after=d.avg)).loc[d.fillQty!=0]
    compare_fields(trades,fills)
    return dict(rows=len(d),daily_fields=len(ref.columns)+1,fills=len(trades),
        fill_fields=len(fills.columns)+1,max_equity_error=float(abs(ref.equity-d.equity).max()),
        stops=int(d.stopped.sum()),catchup_intents=int((d.pending==2).sum()))

def load():
    global step,defaults
    manifest=json.loads((DATA/'reference_manifest.json').read_text())
    assert manifest['candidate_id']==ID==json.loads((DATA/'candidate.json').read_text())['candidate_id']
    for name,h in manifest['files'].items():
        assert hashlib.sha256((DATA/name).read_bytes()).hexdigest()==h
    shared=region(SRC.read_text())
    assert shared.startswith(ID) and shared==region(COMP.read_text())
    step,defaults=compile_step(shared)
    return read('frozen_market_inputs')

# Debug column names are the public CSV contract. Targets use percentage
# points; applied_target and actual_exposure are fractions as in Python.
COLUMNS = dict(line.split() for line in """
is_ready 1
vol_risk volRisk
spy_risk spyRisk
vix_panic_sell panic
hard_vix_zero vixLock
hard_risk hard
base_shadow_target shadow
base_target base
runner_status_code runner
release_status_code releasing
contrarian_episode_latched latch
contrarian_risk_selected hard
contrarian_sma sma
contrarian_price_sma_ratio price/sma
contrarian_cheap cheap
contrarian_eligible eligible
contrarian_active active
final_target target
reason_code reason
day day
rows rows
price price
vix vix
rv20 rv20
rv40 rv40
raw_active rawActive
streak streak
confirmed confirmed
grace grace
r4 gate
lifted lifted
blocked_today blocked
deferred deferred
pending pending
entry_mark mark
locked locked
risk_episode cycle
exit_code exitCode
cash cash
quantity qty
average_entry avg
equity equity
applied_target applied
actual_exposure exposure
equity_before before
fill_qty fillQty
fill_price fillPrice
fee fee
gross gross
catchup_fill catchFill
soft_anchor anchor
campaign campaign
release_age age
""".strip().splitlines())
FIELDS = ('base target applied runner releasing latch active streak grace gate locked '
          'pending hard volRisk spyRisk deferred rawActive confirmed eligible cheap '
          'owner resetReady vixLock calm lifted exitCode').split()

def export_view(d):
    view = pd.DataFrame(index=d.index)
    for name,field in COLUMNS.items():
        if field=='1':
            value=1
        elif field=='price/sma':
            value=d.price/d.sma
        elif field=='rows':
            value=np.arange(len(d))+210
        else:
            value=d[field].astype(float)
        view['parity_'+name]=value
    view['time']=d.index
    view['debug_canonical_tqqq_row']=1
    return view

def compare_export(d,tv):
    # Keep the existing 17d tool intact. Reuse its prefix resolution, canonical
    # date filter, coverage, transition tests and all legacy column checks.
    expected=export_view(d)
    actual=pd.read_csv(tv, float_precision='round_trip')
    def col(key):
        return pd.to_numeric(actual[legacy.resolve_column(list(actual),key)],errors='raise')
    rows=col('debug_canonical_tqqq_row')
    if not rows.isin([0,1]).all() or not rows.eq(1).any():
        raise ValueError('Enable Debug / Parity and export with canonical rows')
    days=pd.to_datetime(col('parity_day')[rows==1],unit='ms',utc=True)
    if days.isna().any() or days.duplicated().any() or not days.is_monotonic_increasing:
        raise ValueError('Invalid or duplicated equity trading day')
    chart=legacy.parse_dates(actual[legacy.resolve_column(list(actual),'time')][rows==1])
    if list(chart.strftime('%Y-%m-%d'))!=days.dt.strftime('%Y-%m-%d').tolist():
        raise ValueError('Host date differs from the exported ETF session')
    clean=pd.DataFrame({k:col(k)[rows==1].to_numpy() for k in expected if k!='time'},
                       index=days.dt.strftime('%Y-%m-%d').tolist())
    clean['time']=clean.index
    clean=clean.loc[:d.index[-1]]
    reference=expected[list(legacy.PINE_TO_REFERENCE)].rename(columns=legacy.PINE_TO_REFERENCE)
    with tempfile.TemporaryDirectory() as temp:
        a,b=Path(temp)/'ref.csv',Path(temp)/'export.csv'
        reference.to_csv(a,index_label='date')
        clean.to_csv(b,index=False)
        result=legacy.compare(a,b,start=d.index[0],end=d.index[-1],tolerance=1e-8)
    if not result['passed'] or not result['exact_all_series_passed']:
        raise ValueError({k:v for k,v in result.items() if k not in ('reference','tradingview')})
    if list(clean.index)!=list(expected.index):
        raise ValueError('Unexpected canonical date range')
    for key,field in COLUMNS.items():
        name='parity_'+key
        exact=field=='1' or field=='rows' or (field in defaults and isinstance(defaults[field],int))
        ok=np.isclose(clean[name],expected[name],rtol=0 if exact else 1e-10,
                      atol=0 if exact else 1e-8,equal_nan=True)
        if not ok.all():
            i=np.flatnonzero(~ok)[0]
            raise ValueError((name,expected.index[i],expected[name].iloc[i],clean[name].iloc[i]))
    return {'rows':len(clean),'columns':len(COLUMNS),'mismatches':0}

def join_tests(source):
    # Exercise the actual Pine join predicates on simulated session keys.
    def accepts(**overrides):
        env=dict(d=4,qDay=4,tDay=4,spDay=4,qPrev=1,tPrev=1,spPrev=1,priorDay=1,
                 q=100,t=50,sp=200,close=20,qEnd=16,tEnd=16,spEnd=16,time_close=17,
                 broken=False,na=lambda x:x is None)
        env.update(overrides)
        for name in ('same','aligned','fresh','interrupted','take'):
            expr=re.search(r'    bool '+name+r' = (.*)',source)[1].replace('math.max','max')
            tree=ast.parse(expr,mode='eval')
            for node in ast.walk(tree):
                if isinstance(node,ast.Attribute) or (isinstance(node,ast.Call) and
                    (not isinstance(node.func,ast.Name) or node.func.id not in ('na','max'))):
                    raise ValueError('unsupported join predicate')
            env[name]=eval(compile(tree,'<Pine session filter>','eval'),{'__builtins__':{},'max':max},env)
            if name=='interrupted' and env[name]:
                env['broken']=True
        return env['take']
    assert accepts() and accepts(qEnd=13,tEnd=13,spEnd=13,time_close=14)
    for key in ('qDay','tDay','spDay','qPrev','tPrev','spPrev'):
        assert not accepts(**{key:2})
    assert not accepts(priorDay=4) and not accepts(tEnd=18)
    assert not accepts(qDay=1,tDay=1,spDay=1) and not accepts(broken=True)

def checks():
    a,b=SRC.read_text(),COMP.read_text()
    join_tests(a)
    assert 'alert(' not in b and 'alertcondition(' not in b and 'varip ' not in b
    assert 'barstate.isconfirmed' not in region(a)
    for src in (a,b):
        assert 'lookahead_on' not in src and 'strategy.' not in src and 'SMA290' not in src
        assert src.count('request.security(')==src.count('lookahead=barmerge.lookahead_off')
        assert len(re.findall(r'^(?:plot\w*|bgcolor)\(',src,re.M))<=64
    assert a.count('official :=')==1 and 'if canonicalRow\n    official := candidate' in a
    assert 'barstate.isconfirmed and alignedToday' in a
    assert 'qDay == d and tDay == d and spDay == d' in a
    assert 'changed or b.lifted or b.pending == 2 or sendDailyCloseConfirmation' in a
    assert 'candidate.day < time_tradingday' in b
    assert set(re.findall(r'"parity_(\w+)"',a))==set(COLUMNS)
    for key,field in COLUMNS.items():
        expr='1' if field=='1' else 'b.price / b.sma' if field=='price/sma' else 'b.'+field
        if isinstance(defaults.get(field),bool):
            expr='('+expr+' ? 1 : 0)'
        assert f'? {expr} : na, "parity_{key}"' in a
    def state(**kw): return SimpleNamespace(**(defaults|kw))
    def tick(p,px=100.,hard=False,vx=20.):
        return step(p,10000000000,px,vx,20.,102.,100.,55.,90.,100.,130.,1.,.03,
                    .06 if hard else .04,None)
    # Locked retry requires the clear streak AND a new runner rising edge.
    owned=state(active=True,owner=True,latch=True,streak=3,mark=100.,qty=1000.,
                cash=0.,target=100.,applied=1.,base=0.)
    assert not tick(owned,80.01,True).stopped
    stop=tick(owned,80.,True)
    assert stop.stopped and stop.locked and not stop.active and stop.streak==0 and stop.base==stop.target
    for _ in range(3):
        stop=tick(stop)
        assert stop.locked
    assert stop.resetReady
    stop.runner,stop.triggers,stop.anchor=1,1,110.
    assert not tick(stop).locked
    wait=tick(state(pending=1,target=100.,gate=True,owner=True,active=True,latch=True),hard=True)
    assert wait.mark is None and wait.deferred and wait.lifted and wait.pending==2
    bought=tick(wait,hard=True)
    assert bought.catchFill and bought.mark==100 and bought.qty>0 and bought.cash>=0
    assert tick(state(qty=1000.,cash=0.,pending=2,target=15.)).fillQty==0
    assert tick(state(qty=1000.,cash=0.,pending=1,target=15.,gate=True)).fillQty<0
    grace=state(active=True,latch=True)
    for age in range(1,5):
        grace=tick(grace,120.,True)
        assert grace.active==(age<=3)
    assert tick(state(),hard=True).volRisk
    assert not tick(state(),vx=25.99).gate and tick(state(),vx=26.01).gate

def differences(d,full):
    diff=d[FIELDS]!=full.loc[d.index,FIELDS]
    changed=diff.any(axis=1)
    return {'rows':len(d),'different_days':int(changed.sum()),
            'last_difference':diff.index[changed][-1] if changed.any() else None,
            'fields':{name:int(n) for name,n in diff.sum().items() if n}}

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--tv',type=Path)
    parser.add_argument('--first-common',help='First synchronized session loaded in TradingView')
    parser.add_argument('--end',default='2026-08-20')
    args=parser.parse_args()
    market=load()
    checks()
    full=run(market,True)
    report={'engine_sha256':hashlib.sha256(region(SRC.read_text()).encode()).hexdigest(),
        'long_proxy':verify(run(market),'long'),'actual_proxy':verify(full,'actual'),
        'host_and_rollback':'source checks and copied-state tests only',
        'TradingView':'NOT RUN','fields':FIELDS}
    native=run(market[market.date>=full.index[0]].reset_index(drop=True))
    prefix=run(market[market.date>=full.index[0]].iloc[:1100].reset_index(drop=True))
    pd.testing.assert_frame_equal(prefix,native.iloc[:len(prefix)],check_exact=True)
    report['native_from_inception']=differences(native,full)
    report['native_final_equity']=float(native.equity.iloc[-1])
    windows=[]
    for offset in range(39):
        end=pd.Timestamp('2026-08-20')-pd.DateOffset(months=offset*3)
        start=str((end-pd.DateOffset(years=5)).date())
        last=str((end-pd.DateOffset(years=1)).date())
        subset=market[(market.date>=start)&(market.date<=str(end.date()))].reset_index(drop=True)
        replay=run(subset)
        windows.append(dict(first=subset.date.iloc[0],end=subset.date.iloc[-1],sessions=len(subset),
            initial=differences(replay,full),recent=differences(replay.loc[last:],full)))
    report['windows']=windows
    report['recent_pass']=sum(w['recent']['different_days']==0 for w in windows)
    # CSV bridge smoke test only. Also inject a wrong cash value to ensure
    # a green legacy result cannot conceal a broken book.
    with tempfile.TemporaryDirectory() as temp:
        path=Path(temp)/'synthetic.csv'
        test=export_view(native)
        test.to_csv(path,index=False)
        compare_export(native,path)
        test.loc[test.index[-1],'parity_cash']+=10
        test.to_csv(path,index=False)
        try:
            compare_export(native,path)
        except ValueError as err:
            assert 'parity_cash' in str(err)
        else:
            raise AssertionError('missed wrong cash')
    if args.tv:
        if not args.first_common or args.first_common<full.index[0] or args.end>full.index[-1]:
            parser.error('Specify first common date and end within frozen TQQQ coverage')
        subset=market[market.date.between(args.first_common,args.end)].reset_index(drop=True)
        assert len(subset)>=210 and subset.date.iloc[0]==args.first_common
        report['TradingView CSV vs seedless proxy']=compare_export(run(subset),args.tv)
    print(json.dumps(report,indent=2))
    if report['recent_pass']!=39: raise SystemExit(1)

if __name__=='__main__':
    main()
