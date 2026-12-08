  modemSignalText: string;
  modemNetworkType: string;
  modemOperator: string;
  internetOnline: boolean;
  currentPingMs: number;
  routerPingMs: number;
  jitterMs: number;
  packetLossPct: number;
  watchdogRunning: boolean;
  busyAction: string;
  healCount: number;
  refreshCount: number;
  lastHealTime: number;
  activeDnsLabel: string;
  connections: WanConnection[];
  discoveredSummary: string;
}

export interface DnsBenchItem {
  name: string;
  ip: string;
  ms: number;
}

export interface SpeedProbeResult {
  downloadMbps: number;
  bytes: number;
  ping1Ms: number;
  ping2Ms: number;
  ok: boolean;
}

export interface SnapshotPayload {
  state: RouterState;
  config: RouterConfig;
  samples: PingSample[];
  logs: LogEntry[];
  batteryOptimized: boolean;
}

export interface NativeEventEnvelope {
  type: 'SNAPSHOT' | 'STATE' | 'SAMPLE' | 'LOG' | 'TOAST' | 'DNS_BENCH' | 'SPEED_RESULT' | 'CONFIG_SAVED' | 'TAB_CHANGED';
  payload: unknown;
}
