import React, { useEffect, useState } from 'react';
import {
  BoltIcon,
  PulseIcon,
  RefreshIcon,
  RocketIcon,
  RouterIcon,
  ShieldIcon,
  SlidersIcon
} from './components/Icons';
import { SparklineChart } from './components/SparklineChart';
import { bridge, defaultSnapshot, fetchSnapshot, subscribeNativeEvents } from './services/bridge';
import type {
  DnsBenchItem,
  LogEntry,
  PingSample,
  RouterConfig,
  RouterState,
  SnapshotPayload,
  SpeedProbeResult,
  TabId
} from './types/router';

export const App: React.FC = () => {
  const [tab, setTab] = useState<TabId>('dashboard');
  const [state, setState] = useState<RouterState>(defaultSnapshot.state);
  const [config, setConfig] = useState<RouterConfig>(defaultSnapshot.config);
  const [draftConfig, setDraftConfig] = useState<RouterConfig>(defaultSnapshot.config);
  const [samples, setSamples] = useState<PingSample[]>([]);
  const [logs, setLogs] = useState<LogEntry[]>([]);
  const [batteryOptimized, setBatteryOptimized] = useState<boolean>(true);
  const [dnsBench, setDnsBench] = useState<DnsBenchItem[]>([]);
  const [speedResult, setSpeedResult] = useState<SpeedProbeResult | null>(null);
  const [toast, setToast] = useState<{ ok: boolean; message: string } | null>(null);
  const [routerHash, setRouterHash] = useState<string>('#/network/wan/info');

  useEffect(() => {
    const initial = fetchSnapshot();
    setState(initial.state);
    setConfig(initial.config);
    setDraftConfig(initial.config);
    setSamples(initial.samples || []);
    setLogs((initial.logs || []).slice().reverse());
    setBatteryOptimized(initial.batteryOptimized);

    const unsub = subscribeNativeEvents((env) => {
      switch (env.type) {
        case 'SNAPSHOT': {
          const snap = env.payload as SnapshotPayload;
          setState(snap.state);
          setConfig(snap.config);
          setDraftConfig(snap.config);
          setSamples(snap.samples || []);
          setLogs((snap.logs || []).slice().reverse());
          setBatteryOptimized(snap.batteryOptimized);
          break;
        }
        case 'STATE':
          setState(env.payload as RouterState);
          break;
        case 'SAMPLE':
          setSamples((prev) => [...prev.slice(-35), env.payload as PingSample]);
          break;
        case 'LOG':
          setLogs((prev) => [env.payload as LogEntry, ...prev].slice(0, 75));
          break;
        case 'CONFIG_SAVED': {
          const c = env.payload as RouterConfig;
          setConfig(c);
          setDraftConfig(c);
          break;
        }
        case 'DNS_BENCH':
          setDnsBench(env.payload as DnsBenchItem[]);
          break;
        case 'SPEED_RESULT':
          setSpeedResult(env.payload as SpeedProbeResult);
          break;
        case 'TAB_CHANGED': {
          const p = env.payload as { tab: TabId };
          setTab(p.tab);
          break;
        }
        case 'TOAST': {
          const t = env.payload as { ok: boolean; message: string };
          setToast(t);
          setTimeout(() => setToast(null), 3800);
          break;
        }
      }
    });
    return unsub;
  }, []);

  const switchTab = (next: TabId, customHash?: string) => {
    setTab(next);
    if (next === 'router') {
      const h = customHash || routerHash;
      setRouterHash(h);
      const cleanIp = config.routerIp.replace(/^https?:\/\//, '').replace(/\/+$/, '');
      bridge.setRouterView(true, `http://${cleanIp}/admin/index.html${h}`);
    } else {
      bridge.setRouterView(false, '');
    }
  };

  const statusPillClass = !state.wifiConnected
    ? 'pill-err'
    : state.internetOnline
      ? 'pill-ok'
      : 'pill-warn';

  const statusText = !state.wifiConnected
    ? 'غير متصل بالواي فاي'
    : state.internetOnline
      ? `متصل • ${state.currentPingMs > 0 ? `${state.currentPingMs}ms` : 'نشط'}`
      : 'توقف في 3G';

  const formatTime = (ts: number) => {
    try {
      return new Date(ts).toLocaleTimeString('ar-EG', { hour12: false });
    } catch {
      return '--:--';
    }
  };

  return (
    <div className="app-shell">
      <header className="top-bar">
        <div className="brand-wrap">
          <div className={`brand-dot ${!state.wifiConnected ? 'off' : state.internetOnline ? '' : 'warn'}`} />
          <div>
            <div className="brand-title">RAOTR</div>
            <div className="brand-sub">{state.routerModel} • {state.modemOperator}</div>
          </div>
        </div>
        <div className={`status-pill ${statusPillClass}`}>
          {statusText}
        </div>
      </header>

      {toast && (
        <div className={`toast-banner ${toast.ok ? 'toast-ok' : 'toast-err'}`}>
          {toast.message}
        </div>
      )}

      <main className="scroll-content">
        {state.busyAction && (
          <div className="busy-bar">{state.busyAction}</div>
        )}

        {tab === 'dashboard' && (
          <>
            <section className="card card-hero">
              <div className="card-header">
                <div className="card-title">
                  <PulseIcon size={18} />
                  <span>نبض واستقرار شبكة 3G</span>
                </div>
                <span style={{ fontSize: 11, color: '#94a3b8' }}>
                  {state.routerAuthenticated ? `متصل بالراوتر (${state.authProtocol})` : 'بانتظار مزامنة الراوتر'}
                </span>
              </div>

              <div className="metrics-grid">
                <div className="metric-box">
                  <div className={`metric-val ${state.currentPingMs > 0 && state.currentPingMs < 130 ? 'green' : 'amber'}`}>
                    {state.currentPingMs > 0 ? `${state.currentPingMs}ms` : '--'}
                  </div>
                  <div className="metric-lbl">بنج الإنترنت</div>
                </div>
                <div className="metric-box">
                  <div className="metric-val cyan">
                    {state.routerPingMs > 0 ? `${state.routerPingMs}ms` : '--'}
                  </div>
                  <div className="metric-lbl">بنج الراوتر</div>
                </div>
                <div className="metric-box">
                  <div className={`metric-val ${state.packetLossPct === 0 ? 'green' : 'amber'}`}>
                    {state.packetLossPct}%
                  </div>
                  <div className="metric-lbl">فقد الحزم</div>
                </div>
              </div>

              <SparklineChart samples={samples} />

              <div className="action-row">
                <button
                  className="btn btn-smart"
                  disabled={Boolean(state.busyAction)}
                  onClick={() => bridge.smartRefresh()}
                >
                  <BoltIcon size={18} />
                  <span>تنشيط ذكي (بدون قطع)</span>
                </button>
                <button
                  className="btn btn-reconnect"
                  disabled={Boolean(state.busyAction)}
                  onClick={() => bridge.reconnectWan(config.targetConnection)}
                >
                  <RefreshIcon size={18} />
                  <span>إعادة اتصال {config.targetConnection}</span>
                </button>
              </div>
            </section>

            <section className="card">
              <div className="card-header">
                <div className="card-title">
                  <ShieldIcon size={18} />
                  <span>حارس الاستقرار التلقائي (الخلفية)</span>
                </div>
                <label className="switch">
                  <input
                    type="checkbox"
                    checked={state.watchdogRunning}
                    onChange={(e) => bridge.toggleWatchdog(e.target.checked)}
                  />
                  <span className="slider" />
                </label>
              </div>
              <div style={{ fontSize: 12, color: '#94a3b8', lineHeight: 1.5 }}>
                يرسل نبضة خفيفة كل {config.heartbeatIntervalSec} ثانية لمنع خمول شريحة الـ 3G. عند التوقف الصامت ينعش الشبكة ذكياً، وإذا تعذر يعيد اتصال <b>{config.targetConnection}</b> تلقائياً.
              </div>
              <div className="metrics-grid">
                <div className="metric-box">
                  <div className="metric-val cyan">{state.refreshCount}</div>
                  <div className="metric-lbl">تنشيط ذكي</div>
                </div>
                <div className="metric-box">
                  <div className="metric-val green">{state.healCount}</div>
                  <div className="metric-lbl">إصلاح تلقائي</div>
                </div>
                <div className="metric-box">
                  <div className="metric-val">{state.jitterMs}ms</div>
                  <div className="metric-lbl">التذبذب Jitter</div>
                </div>
              </div>
            </section>

            <section className="card">
              <div className="card-header">
                <div className="card-title">
                  <RouterIcon size={18} />
                  <span>بروفايلات WAN المكتشفة</span>
                </div>
                <button className="mini-btn" onClick={() => bridge.discoverRouter()}>
                  فحص الراوتر
                </button>
              </div>

              {state.connections.length === 0 ? (
                <div style={{ fontSize: 12, color: '#94a3b8' }}>
                  {state.discoveredSummary}. اضغط "فحص الراوتر" أثناء اتصالك بواي فاي DWR-921 لقراءة البروفايلات.
                </div>
              ) : (
                state.connections.map((c) => (
                  <div className="wan-item" key={c.path + c.name}>
                    <div className="wan-meta">
                      <div className="wan-name">
                        <span
                          style={{
                            width: 9,
                            height: 9,
                            borderRadius: 99,
                            display: 'inline-block',
                            background: c.connected ? '#10b981' : '#64748b'
                          }}
                        />
                        <span>{c.name}</span>
                        {c.isDefaultGateway && (
                          <span style={{ fontSize: 10, color: '#22d3ee' }}>(نشط)</span>
                        )}
                      </div>
                      <div className="wan-sub">
                        IP: {c.ipAddress} • MTU: {c.mtu} • {c.status}
                      </div>
                    </div>
                    <button
                      className="mini-btn"
                      onClick={() => bridge.reconnectWan(c.name)}
                    >
                      Reconnect
                    </button>
                  </div>
                ))
              )}
            </section>

            <section className="card">
              <div className="card-header">
                <div className="card-title">سجل العمليات الحية</div>
                <span style={{ fontSize: 11, color: '#94a3b8' }}>{logs.length} سجل</span>
              </div>
              <div className="log-list">
                {logs.length === 0 ? (
                  <div style={{ fontSize: 12, color: '#94a3b8' }}>لا توجد أحداث مسجلة بعد.</div>
                ) : (
                  logs.slice(0, 18).map((l, idx) => (
                    <div className={`log-item ${l.level}`} key={`${l.timestamp}-${idx}`}>
                      <span style={{ color: '#64748b' }}>[{formatTime(l.timestamp)}] </span>
                      <strong style={{ color: '#22d3ee' }}>{l.tag}: </strong>
                      <span>{l.message}</span>
                    </div>
                  ))
                )}
              </div>
            </section>
          </>
        )}

        {tab === 'boost' && (
          <>
            <section className="card card-hero">
              <div className="card-header">
                <div className="card-title">
                  <RocketIcon size={18} />
                  <span>إضافات تسريع الإنترنت واستقرار 3G</span>
                </div>
                <span style={{ fontSize: 11, color: '#22d3ee' }}>{state.activeDnsLabel}</span>
              </div>

              <div className="preset-grid">
                <button
                  className="preset-card"
                  onClick={() => bridge.applyDns('1.1.1.1', '1.0.0.1', 'Cloudflare السريع')}
                >
                  <span className="preset-title">Cloudflare 1.1.1.1</span>
                  <span className="preset-ip">أقل بنج وأسرع تصفح للـ 3G</span>
                </button>
                <button
                  className="preset-card"
                  onClick={() => bridge.applyDns('94.140.14.14', '94.140.15.15', 'AdGuard حجب الإعلانات')}
                >
                  <span className="preset-title">AdGuard DNS</span>
                  <span className="preset-ip">يحجب الإعلانات ويوفر باقة 3G</span>
                </button>
                <button
                  className="preset-card"
                  onClick={() => bridge.applyDns('8.8.8.8', '8.8.4.4', 'Google DNS')}
                >
                  <span className="preset-title">Google 8.8.8.8</span>
                  <span className="preset-ip">ثبات عالٍ مع جميع التطبيقات</span>
                </button>
                <button
                  className="preset-card"
                  onClick={() => bridge.applyDns('9.9.9.9', '149.112.112.112', 'Quad9 الآمن')}
                >
                  <span className="preset-title">Quad9 9.9.9.9</span>
                  <span className="preset-ip">حماية الشبكة وتصفية الروابط</span>
                </button>
              </div>
            </section>

            <section className="card">
              <div className="card-title">أدوات هندسية لتحسين الـ 3G في راوتر DWR-921</div>
              <div className="action-row">
                <button className="btn btn-secondary" onClick={() => bridge.set3GLock(true)}>
                  تثبيت 3G Only
                </button>
                <button className="btn btn-secondary" onClick={() => bridge.setHealthCheck(true, '1.1.1.1')}>
                  تفعيل Health Check
                </button>
              </div>
              <div className="action-row">
                <button className="btn btn-secondary" onClick={() => bridge.applyMtu(1420)}>
                  ضبط MTU = 1420 للـ 3G
                </button>
                <button className="btn btn-danger" onClick={() => bridge.resetModem()}>
                  إنعاش المودم الداخلي
                </button>
              </div>
            </section>

            <section className="card">
              <div className="card-header">
                <div className="card-title">قياس السرعة وفحص أسرع DNS</div>
                <button className="mini-btn" onClick={() => bridge.runDnsBenchmark()}>
                  اختبار DNS
                </button>
              </div>

              <button className="btn btn-smart btn-full" onClick={() => bridge.runSpeedProbe()}>
                <RocketIcon size={18} />
                <span>فحص سرعة التحميل الحقيقية عبر الراوتر</span>
              </button>

              {speedResult && (
                <div className="metrics-grid">
                  <div className="metric-box">
                    <div className="metric-val green">{speedResult.downloadMbps}</div>
                    <div className="metric-lbl">Mbps تحميل</div>
                  </div>
                  <div className="metric-box">
                    <div className="metric-val cyan">{speedResult.ping1Ms}ms</div>
                    <div className="metric-lbl">Cloudflare</div>
                  </div>
                  <div className="metric-box">
                    <div className="metric-val">{speedResult.ping2Ms}ms</div>
                    <div className="metric-lbl">Google</div>
                  </div>
                </div>
              )}

              {dnsBench.length > 0 && (
                <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                  {dnsBench.map((d) => (
                    <div className="wan-item" key={d.ip}>
                      <div>
                        <div style={{ fontSize: 12, fontWeight: 700 }}>{d.name}</div>
                        <div style={{ fontSize: 11, color: '#94a3b8' }}>{d.ip}</div>
                      </div>
                      <span style={{ fontWeight: 800, color: d.ms > 0 ? '#10b981' : '#f43f5e' }}>
                        {d.ms > 0 ? `${d.ms}ms` : 'فشل'}
                      </span>
                    </div>
                  ))}
                </div>
              )}
            </section>
          </>
        )}

        {tab === 'router' && (
          <div className="router-overlay-bar">
            <div className="chip-scroll">
              <button
                className={`chip-btn ${routerHash === '#/network/wan/info' ? 'active' : ''}`}
                onClick={() => switchTab('router', '#/network/wan/info')}
              >
                صفحة WAN
              </button>
              <button
                className={`chip-btn ${routerHash === '#/network/lte' ? 'active' : ''}`}
                onClick={() => switchTab('router', '#/network/lte')}
              >
                إعدادات 3G/LTE
              </button>
              <button
                className={`chip-btn ${routerHash === '#/status/common' ? 'active' : ''}`}
                onClick={() => switchTab('router', '#/status/common')}
              >
                حالة النظام
              </button>
              <button
                className={`chip-btn ${routerHash === '#/network/wifi' ? 'active' : ''}`}
                onClick={() => switchTab('router', '#/network/wifi')}
              >
                الواي فاي
              </button>
            </div>
            <button className="mini-btn" onClick={() => bridge.reloadRouterView()}>
              تحديث
            </button>
          </div>
        )}

        {tab === 'settings' && (
          <>
            <section className="card">
              <div className="card-title">بيانات الدخول إلى DWR-921</div>

              <div className="field-group">
                <label className="field-label">عنوان الراوتر IP</label>
                <input
                  className="field-input"
                  value={draftConfig.routerIp}
                  onChange={(e) => setDraftConfig({ ...draftConfig, routerIp: e.target.value })}
                />
              </div>

              <div className="field-group">
                <label className="field-label">اسم المستخدم</label>
                <input
                  className="field-input"
                  value={draftConfig.username}
                  onChange={(e) => setDraftConfig({ ...draftConfig, username: e.target.value })}
                />
              </div>

              <div className="field-group">
                <label className="field-label">كلمة المرور</label>
                <input
                  type="password"
                  className="field-input"
                  value={draftConfig.password}
                  onChange={(e) => setDraftConfig({ ...draftConfig, password: e.target.value })}
                />
              </div>

              <div className="field-group">
                <label className="field-label">اسم اتصال WAN المستهدف</label>
                <input
                  className="field-input"
                  value={draftConfig.targetConnection}
                  onChange={(e) => setDraftConfig({ ...draftConfig, targetConnection: e.target.value })}
                />
              </div>
            </section>

            <section className="card">
              <div className="card-title">ضبط حارس الاستقرار و Android 13</div>

              <div className="field-group">
                <label className="field-label">فاصل نبضة التنشيط (ثانية)</label>
                <input
                  type="number"
                  min={5}
                  max={60}
                  className="field-input"
                  value={draftConfig.heartbeatIntervalSec}
                  onChange={(e) =>
                    setDraftConfig({ ...draftConfig, heartbeatIntervalSec: Number(e.target.value) || 12 })
                  }
                />
              </div>

              <div className="field-group">
                <label className="field-label">عدد مرات الفشل قبل إعادة الاتصال التلقائي</label>
                <input
                  type="number"
                  min={2}
                  max={10}
                  className="field-input"
                  value={draftConfig.autoHealFailThreshold}
                  onChange={(e) =>
                    setDraftConfig({ ...draftConfig, autoHealFailThreshold: Number(e.target.value) || 3 })
                  }
                />
              </div>

              <div className="toggle-row">
                <div className="toggle-text">
                  <span className="toggle-title">إعادة اتصال تلقائية عند الانقطاع</span>
                  <span className="toggle-desc">يصلح التجمد الصامت تلقائياً بدون تدخلك</span>
                </div>
                <label className="switch">
                  <input
                    type="checkbox"
                    checked={draftConfig.autoHealEnabled}
                    onChange={(e) => setDraftConfig({ ...draftConfig, autoHealEnabled: e.target.checked })}
                  />
                  <span className="slider" />
                </label>
              </div>

              <div className="toggle-row">
                <div className="toggle-text">
                  <span className="toggle-title">عزل مسار الواي فاي للراوتر</span>
                  <span className="toggle-desc">يمنع نظام أندرويد 13 من التحويل لبيانات الجوال</span>
                </div>
                <label className="switch">
                  <input
                    type="checkbox"
                    checked={draftConfig.bindWifiStrictly}
                    onChange={(e) => setDraftConfig({ ...draftConfig, bindWifiStrictly: e.target.checked })}
                  />
                  <span className="slider" />
                </label>
              </div>

              <div className="toggle-row">
                <div className="toggle-text">
                  <span className="toggle-title">تثبيت المعالج في الخلفية (WakeLock)</span>
                  <span className="toggle-desc">يضمن استمرار الحارس أثناء إطفاء الشاشة</span>
                </div>
                <label className="switch">
                  <input
                    type="checkbox"
                    checked={draftConfig.keepScreenAwakeLock}
                    onChange={(e) => setDraftConfig({ ...draftConfig, keepScreenAwakeLock: e.target.checked })}
                  />
                  <span className="slider" />
                </label>
              </div>

              {batteryOptimized && (
                <button
                  className="btn btn-reconnect btn-full"
                  onClick={() => bridge.requestIgnoreBatteryOptimization()}
                >
                  استثناء التطبيق من توفير بطارية Realme UI
                </button>
              )}

              <button
                className="btn btn-smart btn-full"
                onClick={() => bridge.saveConfig(draftConfig)}
              >
                حفظ الإعدادات وتطبيقها
              </button>
            </section>
          </>
        )}
      </main>

      <nav className="bottom-nav">
        <button className={`nav-btn ${tab === 'dashboard' ? 'active' : ''}`} onClick={() => switchTab('dashboard')}>
          <PulseIcon size={20} />
          <span>النبض الذكي</span>
        </button>
        <button className={`nav-btn ${tab === 'boost' ? 'active' : ''}`} onClick={() => switchTab('boost')}>
          <RocketIcon size={20} />
          <span>المسرّع</span>
        </button>
        <button className={`nav-btn ${tab === 'router' ? 'active' : ''}`} onClick={() => switchTab('router')}>
          <RouterIcon size={20} />
          <span>صفحة الراوتر</span>
        </button>
        <button className={`nav-btn ${tab === 'settings' ? 'active' : ''}`} onClick={() => switchTab('settings')}>
          <SlidersIcon size={20} />
          <span>الإعدادات</span>
        </button>
      </nav>
    </div>
  );
};
