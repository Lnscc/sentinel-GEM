export type StatisticMetric = {
  id: string;
  group: string;
  label: string;
  value: number | null;
  unit: string;
  scope: "INVENTORY" | "PERIOD" | "RUNTIME";
  definition: string;
  from: string | null;
  to: string | null;
  unavailableReason: string | null;
};

export type StatisticsReport = {
  generatedAt: string;
  period: { from: string; to: string };
  visibleVersion: string;
  visibleVersionStatus?: string | null;
  metrics: StatisticMetric[];
  operations?: OperationsStatisticsReport;
  recentRuns: {
    kind: "IMPORT" | "STORY";
    status: string;
    startedAt: string;
    completedAt: string | null;
  }[];
};

export function formatTimestamp(value: string) {
  return new Date(value).toLocaleString("de-DE", { dateStyle: "medium", timeStyle: "long" });
}

export type StorageSample = {
  measuredAt: string;
  databaseBytes: number | null;
  diskTotalBytes: number | null;
  diskUsedBytes: number | null;
  diskAvailableBytes: number | null;
};

export type CleanupStatus = {
  id: string;
  label: string;
  enabled: boolean;
  measuredAt: string;
  lastSuccessAt: string | null;
  eligible: number | null;
  protectedRows: number | null;
  capped: boolean;
  definition: string;
  unavailableReason: string | null;
};

export type OperationsStatisticsReport = {
  measuredAt: string | null;
  lastAttemptAt: string | null;
  unavailableReason: string | null;
  stale: boolean;
  metrics: StatisticMetric[];
  storageHistory: StorageSample[];
  cleanups: CleanupStatus[];
};

export function formatBytes(value: number) {
  const units = ["B", "KiB", "MiB", "GiB", "TiB"];
  const power = value > 0 ? Math.min(Math.floor(Math.log(value) / Math.log(1024)), units.length - 1) : 0;
  return `${(value / 1024 ** power).toLocaleString("de-DE", { maximumFractionDigits: 2 })} ${units[power]}`;
}
