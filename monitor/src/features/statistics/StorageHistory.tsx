import { Box, Paper, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, Typography } from "@mui/material";
import { formatBytes, formatTimestamp, type StorageSample } from "./statisticsTypes";

const series = [
  { key: "databaseBytes", label: "Datenbank", color: "#1976d2" },
  { key: "diskUsedBytes", label: "Datenträger belegt", color: "#b16b00" },
] as const;

function lines(samples: StorageSample[], key: "databaseBytes" | "diskUsedBytes", start: number, span: number, maximum: number) {
  const segments: string[][] = [[]];
  let previous: number | undefined;
  for (const sample of samples) {
    const time = Date.parse(sample.measuredAt);
    const value = sample[key];
    if (value === null || (previous !== undefined && time - previous > 15 * 60_000)) segments.push([]);
    if (value !== null) segments.at(-1)!.push(`${60 + (time - start) / span * 700},${170 - value / maximum * 150}`);
    previous = time;
  }
  return segments.filter((segment) => segment.length > 0);
}

export default function StorageHistory({ samples }: { samples: StorageSample[] }) {
  const first = samples[0];
  const last = samples.at(-1);
  const start = first ? Date.parse(first.measuredAt) : 0;
  const span = last ? Math.max(Date.parse(last.measuredAt) - start, 1) : 1;
  const maximum = Math.max(1, ...samples.flatMap((sample) => [sample.databaseBytes ?? 0, sample.diskUsedBytes ?? 0]));
  return (
    <Box component="section" aria-label="Speicherverlauf" sx={{ mb: 4 }}>
      <Typography variant="h2" sx={{ mb: 0.5 }}>Speicherverlauf</Typography>
      <Typography color="text.secondary" sx={{ mb: 2 }}>Messungen der letzten sieben Tage, unabhängig vom gewählten Statistikzeitraum. Vor Beginn der Erfassung und bei fehlenden Messwerten gibt es keine Verbrauchswerte; Lücken werden nicht aufgefüllt.</Typography>
      {!first || !last ? <Typography>Noch keine Speichermessungen vorhanden.</Typography> : <>
        <Typography variant="body2">Verfügbare Messungen: <time dateTime={first.measuredAt}>{formatTimestamp(first.measuredAt)}</time> bis <time dateTime={last.measuredAt}>{formatTimestamp(last.measuredAt)}</time>.</Typography>
        <Typography variant="caption" component="p" sx={{ mt: 1 }}>Skala: 0 B bis {formatBytes(maximum)}.</Typography>
        <Box component="svg" role="img" aria-label="Speicherverlauf für Datenbank und belegten Datenträger" viewBox="0 0 800 180" preserveAspectRatio="none" sx={{ width: "100%", height: { xs: 160, md: 220 }, color: "text.secondary", my: 1 }}>
          <title>Speicherbelegung nach Messzeitpunkt; Messlücken bleiben offen</title>
          <path d="M60 20V170H760" fill="none" stroke="currentColor" />
          {series.flatMap(({ key, color }) => lines(samples, key, start, span, maximum).map((segment, index) => <g key={`${key}-${index}`}>
            <polyline data-series={key} points={segment.join(" ")} fill="none" stroke={color} strokeWidth="2" />
            {segment.length === 1 && <circle cx={segment[0].split(",")[0]} cy={segment[0].split(",")[1]} r="3" fill={color} />}
          </g>))}
        </Box>
        <Box sx={{ display: "flex", flexWrap: "wrap", gap: 2, mb: 1 }}>{series.map(({ key, label, color }) => <Typography key={key} variant="body2"><Box component="span" aria-hidden="true" sx={{ display: "inline-block", width: 20, borderTop: `3px solid ${color}`, mr: 1 }} />{label}</Typography>)}</Box>
        <Box component="details">
          <Box component="summary" sx={{ cursor: "pointer", py: 1 }}>Messwerte als Tabelle ({samples.length})</Box>
          <TableContainer component={Paper} variant="outlined" sx={{ maxHeight: 400 }}>
            <Table size="small" stickyHeader aria-label="Speichermessungen">
              <TableHead><TableRow>{["Messzeitpunkt", "Datenbank", "Datenträger gesamt", "Datenträger belegt", "Verfügbar"].map((label) => <TableCell key={label}>{label}</TableCell>)}</TableRow></TableHead>
              <TableBody>{samples.map((sample) => <TableRow key={sample.measuredAt}>
                <TableCell><time dateTime={sample.measuredAt}>{formatTimestamp(sample.measuredAt)}</time></TableCell>
                {[sample.databaseBytes, sample.diskTotalBytes, sample.diskUsedBytes, sample.diskAvailableBytes].map((value, index) => <TableCell key={index}>{value === null ? "Nicht verfügbar" : formatBytes(value)}</TableCell>)}
              </TableRow>)}</TableBody>
            </Table>
          </TableContainer>
        </Box>
      </>}
    </Box>
  );
}
