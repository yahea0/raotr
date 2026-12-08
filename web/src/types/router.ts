export type TabId = 'dashboard' | 'boost' | 'router' | 'settings';

export interface RouterConfig {
  routerIp: string;
  username: string;
  password: string;
  targetConnection: string;
  probeHost: string;
  secondaryProbeHost: string;
  heartbeatIntervalSec: number;
  autoHealEnabled: boolean;
  autoHealFailThreshold: number;
  bindWifiStrictly: boolean;
  keepScreenAwakeLock: boolean;
}

export interface WanConnection {
  path: string;
  name: string;
  type: string;
  status: string;
  connected: boolean;
  isDefaultGateway: boolean;
  ipAddress: string;
  gateway: string;
  dnsServers: string;
  networkMode: string;
  mtu: number;
  healthCheckEnabled: boolean;
  healthCheckIp: string;
}

export interface PingSample {
  timestamp: number;
  internetMs: number;
  routerMs: number;
  ok: boolean;
}

export interface LogEntry {
  timestamp: number;
  level: 'OK' | 'INFO' | 'WARN' | 'ERR' | string;
  tag: string;
  message: string;
}

export interface RouterState {
  wifiConnected: boolean;
  wifiRssiDbm: number;
  wifiLinkMbps: number;
  wifiFreqMhz: number;
  routerReachable: boolean;
  routerAuthenticated: boolean;
  authProtocol: string;
  routerModel: string;
  firmwareVersion: string;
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
