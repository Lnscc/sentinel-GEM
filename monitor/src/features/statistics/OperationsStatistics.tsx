import { Alert, Box, Typography } from "@mui/material";
import CleanupStatistics from "./CleanupStatistics";
import StatisticSection from "./StatisticSection";
import StorageHistory from "./StorageHistory";
import { formatTimestamp, type OperationsStatisticsReport } from "./statisticsTypes";

export default function OperationsStatistics({ operations }: { operations: OperationsStatisticsReport }) {
  return (
    <Box component="section" aria-label="Betriebszustand" sx={{ my: 4 }}>
      {operations.stale && <Alert severity="warning" sx={{ mb: 2 }}>Die Betriebsmesswerte sind veraltet. Der letzte Messstand bleibt sichtbar.</Alert>}
      {operations.unavailableReason && <Alert severity="warning" sx={{ mb: 2 }}>{operations.unavailableReason}</Alert>}
      <Typography color="text.secondary" sx={{ mb: 2 }}>
        {operations.measuredAt ? <>Stand der Betriebsmessung: <time dateTime={operations.measuredAt}>{formatTimestamp(operations.measuredAt)}</time>.</> : "Noch keine Betriebsmessung vorhanden."}
        {operations.lastAttemptAt && <> Letzter Messversuch: <time dateTime={operations.lastAttemptAt}>{formatTimestamp(operations.lastAttemptAt)}</time>.</>}
      </Typography>
      <StatisticSection title="Speicherbelegung" description="Datenbank und Datenträger werden getrennt gemessen. Aktuelle Messwerte gelten unabhängig vom gewählten Statistikzeitraum." metrics={operations.metrics.filter((metric) => metric.group === "storage")} />
      <StorageHistory samples={operations.storageHistory} />
      <CleanupStatistics cleanups={operations.cleanups} />
      <StatisticSection title="Datenaktualität" description="Alter des letzten erfolgreichen Imports und Story-Laufs zum Messzeitpunkt. Story-Werte gelten für die sichtbare ACTIVE-Version; der Beginn bezeichnet den erfolgreichen Abschluss." metrics={operations.metrics.filter((metric) => metric.group === "freshness")} />
    </Box>
  );
}
