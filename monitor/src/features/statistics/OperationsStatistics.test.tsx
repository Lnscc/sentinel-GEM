import { cleanup, render, screen, within } from "@testing-library/react";
import { afterEach, describe, expect, it } from "vitest";
import OperationsStatistics from "./OperationsStatistics";
import { formatBytes, type OperationsStatisticsReport, type StatisticMetric } from "./statisticsTypes";

const measuredAt = "2026-12-10T12:00:00Z";
const metric = (id: string, value: number | null, group = "storage"): StatisticMetric => ({
  id, group, label: id, value, unit: group === "storage" ? "Bytes" : "Sekunden", scope: "INVENTORY",
  definition: "Gemessener Bestand.", from: null, to: measuredAt, unavailableReason: value === null ? "Messquelle fehlt." : null,
});

const operations = (): OperationsStatisticsReport => ({
  measuredAt, lastAttemptAt: measuredAt, stale: false, unavailableReason: null,
  metrics: [metric("databaseBytes", 1024 ** 3), metric("diskAvailableBytes", null), metric("lastImportAge", 0, "freshness")],
  storageHistory: [],
  cleanups: [{ id: "seven-day", label: "Sieben-Tage-Bereinigung", enabled: true, measuredAt, lastSuccessAt: null, eligible: 0, protectedRows: 12, capped: false, definition: "Abgelaufene Artikel mit Schutzfristen.", unavailableReason: null }],
});

describe("OperationsStatistics", () => {
  afterEach(cleanup);

  it("zeigt Speicher, Aktualität und Bereinigung mit fehlenden Messquellen und echtem Nullbestand", () => {
    render(<OperationsStatistics operations={operations()} />);
    expect(screen.getByText("1 GiB")).toBeInTheDocument();
    expect(screen.getByText("Nicht verfügbar")).toBeInTheDocument();
    expect(screen.getByText(/Messquelle fehlt/)).toBeInTheDocument();
    expect(screen.getByText("0")).toBeInTheDocument();
    expect(screen.getByText(/Bereinigungsfähiger Rückstand: 0 Datensätze/)).toBeInTheDocument();
    expect(screen.getByText(/Regulär geschützt: 12 Datensätze/)).toBeInTheDocument();
    expect(screen.getByText(/Noch kein erfolgreicher Lauf erfasst/)).toBeInTheDocument();
    expect(screen.getByText("Noch keine Speichermessungen vorhanden.")).toBeInTheDocument();
    expect(screen.getAllByText(/Messzeitpunkt/).length).toBeGreaterThan(0);
  });

  it("behält veraltete Messwerte und kennzeichnet begrenzte Rückstandsmessungen", () => {
    const report = operations();
    report.stale = true;
    report.unavailableReason = "Letzter Messversuch fehlgeschlagen.";
    report.cleanups[0] = { ...report.cleanups[0], enabled: false, eligible: null, capped: true, unavailableReason: "Abfragezeit überschritten." };
    render(<OperationsStatistics operations={report} />);
    expect(screen.getByText(/Betriebsmesswerte sind veraltet/)).toBeInTheDocument();
    expect(screen.getByText("Letzter Messversuch fehlgeschlagen.")).toBeInTheDocument();
    expect(screen.getByText("1 GiB")).toBeInTheDocument();
    expect(screen.getByText("Deaktiviert")).toBeInTheDocument();
    expect(screen.getByText(/Die Anzahlen sind Untergrenzen/)).toBeInTheDocument();
    expect(screen.getByText(/Bereinigungsfähiger Rückstand: Nicht verfügbar/)).toBeInTheDocument();
    expect(screen.getByText(/Letzter erfolgreicher Lauf: Nicht verfügbar/)).toBeInTheDocument();
  });

  it("füllt fehlende Messungen und zeitliche Lücken im Verlauf nicht auf", () => {
    const report = operations();
    report.storageHistory = [
      { measuredAt: "2026-12-10T11:00:00Z", databaseBytes: 1024, diskTotalBytes: 8192, diskUsedBytes: 4096, diskAvailableBytes: 4096 },
      { measuredAt: "2026-12-10T11:05:00Z", databaseBytes: null, diskTotalBytes: 8192, diskUsedBytes: 4096, diskAvailableBytes: 4096 },
      { measuredAt: "2026-12-10T11:10:00Z", databaseBytes: 2048, diskTotalBytes: null, diskUsedBytes: null, diskAvailableBytes: null },
      { measuredAt, databaseBytes: 2048, diskTotalBytes: 8192, diskUsedBytes: 4096, diskAvailableBytes: 4096 },
    ];
    const { container } = render(<OperationsStatistics operations={report} />);
    expect(screen.getByRole("img", { name: /Speicherverlauf für Datenbank/ })).toBeInTheDocument();
    expect(container.querySelectorAll('polyline[data-series="databaseBytes"]')).toHaveLength(3);
    expect(container.querySelectorAll('polyline[data-series="diskUsedBytes"]')).toHaveLength(2);
    expect(within(screen.getByRole("table", { name: "Speichermessungen", hidden: true })).getAllByRole("row", { hidden: true })).toHaveLength(5);
  });

  it("unterscheidet fehlende Betriebs- und Speichermessungen", () => {
    const report = operations();
    report.measuredAt = null;
    report.metrics = [];
    report.cleanups = [];
    render(<OperationsStatistics operations={report} />);
    expect(screen.getByText(/Noch keine Betriebsmessung vorhanden/)).toBeInTheDocument();
    expect(screen.getByText("Keine Messwerte zur Bereinigung vorhanden.")).toBeInTheDocument();
    expect(formatBytes(0)).toBe("0 B");
    expect(formatBytes(1536)).toBe("1,5 KiB");
  });
});
