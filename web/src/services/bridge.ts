import type { NativeEventEnvelope, RouterConfig, SnapshotPayload } from '../types/router';

interface AndroidBridgeApi {
  getSnapshot(): string;
  smartRefresh(): void;
  reconnectWan(targetName: string): void;
  resetModem(): void;
  discoverRouter(): void;
  applyDns(primary: string, secondary: string, label: string): void;
  setHealthCheck(enable: boolean, ip: string): void;
  set3GLock(lock3G: boolean): void;
  applyMtu(mtu: number): void;
  runDnsBenchmark(): void;
  runSpeedProbe(): void;
  toggleWatchdog(enable: boolean): void;
  saveConfig(jsonStr: string): void;
  setRouterView(show: boolean, url: string): void;
  reloadRouterView(): void;
  requestIgnoreBatteryOptimization(): void;
}

declare global {
  interface Window {
    RaotrNative?: AndroidBridgeApi;
    __onRaotrEvent?: (rawJson: string) => void;
  }
}

export const defaultSnapshot: SnapshotPayload = {
  state: {
    wifiConnected: false,
    wifiRssiDbm: -127,
    wifiLinkMbps: 0,
    wifiFreqMhz: 0,
    routerReachable: false,
    routerAuthenticated: false,
    authProtocol: 'ANWEB',
    routerModel: 'D-Link DWR-921',
    firmwareVersion: '--',
    modemSignalText: '--',
    modemNetworkType: '3G / HSPA+',
    modemOperator: 'Rami Levy / Pelephone',
    internetOnline: false,
    currentPingMs: -1,
    routerPingMs: -1,
    jitterMs: 0,
    packetLossPct: 0,
    watchdogRunning: false,
    busyAction: '',
    healCount: 0,
    refreshCount: 0,
    lastHealTime: 0,
    activeDnsLabel: 'تلقائي',
    connections: [],
    discoveredSummary: 'جاري الفحص الأولي...'
  },
  config: {
    routerIp: '192.168.0.1',
    username: 'admin',
    password: 'admin01',
    targetConnection: 'mobile',
    probeHost: '1.1.1.1',
    secondaryProbeHost: '8.8.8.8',
    heartbeatIntervalSec: 12,
    autoHealEnabled: true,
    autoHealFailThreshold: 3,
    bindWifiStrictly: true,
    keepScreenAwakeLock: false
  },
  samples: [],
  logs: [],
  batteryOptimized: true
};

export function hasNativeBridge(): boolean {
  return typeof window !== 'undefined' && typeof window.RaotrNative !== 'undefined';
}

export function fetchSnapshot(): SnapshotPayload {
  try {
    if (window.RaotrNative) {
      return JSON.parse(window.RaotrNative.getSnapshot()) as SnapshotPayload;
    }
  } catch {
    // Fallback for preview
  }
  return defaultSnapshot;
}

export const bridge = {
  smartRefresh: () => window.RaotrNative?.smartRefresh(),
  reconnectWan: (target = 'mobile') => window.RaotrNative?.reconnectWan(target),
  resetModem: () => window.RaotrNative?.resetModem(),
  discoverRouter: () => window.RaotrNative?.discoverRouter(),
  applyDns: (primary: string, secondary: string, label: string) =>
    window.RaotrNative?.applyDns(primary, secondary, label),
  setHealthCheck: (enable: boolean, ip: string) => window.RaotrNative?.setHealthCheck(enable, ip),
  set3GLock: (lock3G: boolean) => window.RaotrNative?.set3GLock(lock3G),
  applyMtu: (mtu: number) => window.RaotrNative?.applyMtu(mtu),
  runDnsBenchmark: () => window.RaotrNative?.runDnsBenchmark(),
  runSpeedProbe: () => window.RaotrNative?.runSpeedProbe(),
  toggleWatchdog: (enable: boolean) => window.RaotrNative?.toggleWatchdog(enable),
  saveConfig: (cfg: RouterConfig) => window.RaotrNative?.saveConfig(JSON.stringify(cfg)),
  setRouterView: (show: boolean, url: string) => window.RaotrNative?.setRouterView(show, url),
  reloadRouterView: () => window.RaotrNative?.reloadRouterView(),
  requestIgnoreBatteryOptimization: () => window.RaotrNative?.requestIgnoreBatteryOptimization()
};

export function subscribeNativeEvents(handler: (env: NativeEventEnvelope) => void): () => void {
  window.__onRaotrEvent = (rawJson: string) => {
    try {
      const parsed = JSON.parse(rawJson) as NativeEventEnvelope;
      handler(parsed);
    } catch {
      // Ignore malformed chunk
    }
  };
  return () => {
    window.__onRaotrEvent = undefined;
  };
}
