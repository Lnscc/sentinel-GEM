import { Box, Paper, Typography } from "@mui/material";
import { formatTimestamp, type CleanupStatus } from "./statisticsTypes";

export default function CleanupStatistics({ cleanups }: { cleanups: CleanupStatus[] }) {
  return (
    <Box component="section" aria-label="Bereinigung" sx={{ mb: 4 }}>
      <Typography variant="h2" sx={{ mb: 0.5 }}>Bereinigung</Typography>
      <Typography color="text.secondary" sx={{ mb: 2 }}>Gelöschte Datensätze bedeuten nicht automatisch mehr freien Festplattenplatz.</Typography>
      {cleanups.length === 0 && <Typography>Keine Messwerte zur Bereinigung vorhanden.</Typography>}
      <Box sx={{ display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(min(100%, 280px), 1fr))", gap: 2 }}>
        {cleanups.map((cleanup) => <Paper component="article" variant="outlined" key={cleanup.id} sx={{ p: 2.5, overflowWrap: "anywhere" }}>
          <Typography component="h3" sx={{ fontWeight: 700 }}>{cleanup.label}</Typography>
          <Typography sx={{ my: 1 }}>{cleanup.enabled ? "Aktiviert" : "Deaktiviert"}</Typography>
          <Typography>Letzter erfolgreicher Lauf: {cleanup.lastSuccessAt ? <time dateTime={cleanup.lastSuccessAt}>{formatTimestamp(cleanup.lastSuccessAt)}</time> : cleanup.unavailableReason ? "Nicht verfügbar" : "Noch kein erfolgreicher Lauf erfasst"}.</Typography>
          <Typography sx={{ mt: 1 }}>Bereinigungsfähiger Rückstand: {cleanup.eligible === null ? "Nicht verfügbar" : `${cleanup.eligible.toLocaleString("de-DE")} Datensätze`}.</Typography>
          <Typography>Regulär geschützt: {cleanup.protectedRows === null ? "Nicht verfügbar" : `${cleanup.protectedRows.toLocaleString("de-DE")} Datensätze`}.</Typography>
          {cleanup.capped && <Typography sx={{ mt: 1, fontWeight: 700 }}>Begrenzte Stichprobe: Die Anzahlen sind Untergrenzen, keine vollständigen Bestandszahlen.</Typography>}
          <Typography variant="body2" color="text.secondary" sx={{ mt: 1 }}>{cleanup.definition}</Typography>
          {cleanup.unavailableReason && <Typography variant="body2" sx={{ mt: 1 }}>{cleanup.unavailableReason}</Typography>}
          <Typography variant="caption" component="p" sx={{ mt: 1 }}>Messzeitpunkt: <time dateTime={cleanup.measuredAt}>{formatTimestamp(cleanup.measuredAt)}</time></Typography>
        </Paper>)}
      </Box>
    </Box>
  );
}
