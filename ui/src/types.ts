export type CellStatus =
  | 'NOT_TOUCHED'
  | 'PROVEN_UNCHANGED'
  | 'RESCORED'
  | 'DECISION_FLIPPED';

export type RepairStrategy =
  | 'SAFE_RANGE'
  | 'DIRECTIONAL_SAFE_RANGE'
  | 'BUCKETED_SAFE_RANGE'
  | 'FLAG_INVARIANT_PARTIAL'
  | 'MATCHING_KEYS'
  | 'FULL_REPLAY';

export interface EngineMetrics {
  eventsScored: number;
  eventsPerSec: number;
  avgBatchLatencyMs: number;
  p99BatchLatencyMs: number;
  heapUsedMb: number;
  heapMaxMb: number;
  arrowOffHeapMb: number;
  baselineOffHeapMb: number;
  ringOffHeapMb: number;
  liveBaselineVersions: number;
  freedBaselineVersions: number;
  totalFlagged: number;
  totalRepairs: number;
  totalFlips: number;
  uniqueKeys: number;
  streamCursor: number;
  streamTotal: number;
  batchSize: number;
  retainedCount: number;
  sseClients: number;
}

export interface TapeCell {
  batchId: number;
  size: number;
  keyCount: number;
  initialVersion: number;
  status: CellStatus;
  flips: number;
  flagged: number;
}

export interface FlaggedEvent {
  batchId: number;
  eventIndex: number;
  timestamp: number;
  keyName: string;
  cpu: number;
  mem: number;
  latency: number;
  statusCode: number;
  score: number;
  baselineVersionId: number;
}

export interface RepairSummary {
  strategy: RepairStrategy;
  confirmationsReceived: number;
  admittedRemoved: number;
  touchedKeys: number;
  batchesChecked: number;
  batchesNotTouched: number;
  batchesProvenUnchanged: number;
  batchesRescored: number;
  batchesFlipped: number;
  pairsChecked: number;
  pairsSkipped: number;
  pairsRescored: number;
  rowsTotal: number;
  rowsRescored: number;
  rowsSkippedMatching: number;
  touchedSkipPct: number;
  matchingRowSkipPct: number;
  overallRowSkipPct: number;
  decisionFlips: number;
  repairTimeMs: number;
  baselineVersionId: number;
  certificateSeq?: number;
  certificateHash?: string;
  certificateBytes?: number;
  certificateWriteMs?: number;
  timestampMs: number;
}

export type VerifyStatus =
  | 'PASS'
  | 'SPOT_AUDITED'
  | 'AUDITED'
  | 'FAIL'
  | 'NOT_CHECKABLE'
  | 'RECOVERY_NEEDED';

export interface BatchVerifyResult {
  batchId: number;
  status: VerifyStatus;
  checkedKeys: number;
  notCheckableKeys: number;
  failedKeys: number;
  reason: string;
}

export interface VerificationResponse {
  status: VerifyStatus;
  mode: 'standard' | 'audit' | 'spot';
  chainValid: boolean;
  tailAnchorValid: boolean;
  modelHashesValid: boolean;
  certificatesChecked: number;
  entriesChecked: number;
  spotSampledEntries?: number;
  spotPoolEntries?: number;
  spotDetectionProb10PctForgery?: number;
  notCheckableCount: number;
  latestCertificateHash: string | null;
  latestSequence: number;
  verifyTimeMs: number;
  failures: string[];
  recoveryNotes: string[];
  perBatch: BatchVerifyResult[];
}

export interface NodeStatus {
  nodeId: string;
  partitionId: number;
  totalPartitions: number;
  listenPort: number;
  peerHost: string;
  peerPort: number;
  snapshotId: number;
  correctionsApplied: number;
  correctionsSent: number;
  duplicatesIgnored: number;
  checksumFailures: number;
  certificatesRejected?: number;
  lastRejectionReason?: string;
  peerAnchorHashes?: Record<string, string>;
  outOfOrderBuffered: number;
  bytesSent: number;
  bytesReceived: number;
  peerReachable: boolean;
  sourceWatermarks: Record<string, number>;
  recentCorrections: string[];
}

export interface AppState {
  timestampMs: number;
  metrics: EngineMetrics;
  tape: TapeCell[];
  flagged: FlaggedEvent[];
  lastRepair: Partial<RepairSummary>;
  nodes: NodeStatus[];
}

export interface BatchKeyDetail {
  keyId: number;
  keyName: string;
  rowCount: number;
  status: CellStatus;
  versionUsed: number;
  flips: number;
  m: number[];
  zMax: number[];
  meanUsed: number[];
  stdUsed: number[];
  meanNew: number[];
  stdNew: number[];
  lhs: number[];
  guard: number[];
  rhs: number[];
  featureSafe: boolean[];
}

export interface BatchDetailResponse {
  batchId: number;
  size: number;
  initialBaselineVersionId: number;
  status: CellStatus;
  flips: number;
  keys: BatchKeyDetail[];
}

export interface JoinBenchRow {
  strategy: string;
  batchSize: number;
  avgLatencyUs: number;
  p99LatencyUs: number;
  avgLatencyMs: number;
  p99LatencyMs: number;
  eventsPerSec: number;
  allocBytesPerEvent: number;
  gcCount: number;
  vectorLanes: number;
}

export interface RepairBenchRow {
  sweep: string;
  strategy: RepairStrategy;
  batchSize: number;
  nTrees: number;
  contaminationRate: number;
  repairTimeMs: number;
  rowsTotal: number;
  rowsRescored: number;
  rowsSkippedMatching: number;
  touchedKeys: number;
  admittedRemoved: number;
  touchedPairs: number;
  pairsSkipped: number;
  pairsRescored: number;
  touchedSkipPct: number;
  matchingRowSkipPct: number;
  overallRowSkipPct: number;
  batchesTotal: number;
  batchesRescored: number;
  batchesProvenUnchanged: number;
  batchesNotTouched: number;
  decisionFlips: number;
  gcDelta: number;
  offHeapBytes: number;
}

export interface BenchmarksPayload {
  join: {
    timestampMs: number;
    javaVersion: string;
    os: string;
    cpus: number;
    warmupIterations: number;
    measurementIterations: number;
    forks: number;
    vectorLanes: number;
    results: JoinBenchRow[];
  } | null;
  repair: {
    timestampMs: number;
    javaVersion: string;
    os: string;
    cpus: number;
    retainedEvents: number;
    uniqueKeys: number;
    arrowOffHeapBytes: number;
    baselineOffHeapBytes: number;
    results: RepairBenchRow[];
  } | null;
  marginOverhead: {
    events: number;
    batchSize: number;
    nTrees: number;
    nsPerEventWithoutMargins: number;
    nsPerEventWithMargins: number;
    overheadNsPerEvent: number;
    overheadPct: number;
  } | null;
}
