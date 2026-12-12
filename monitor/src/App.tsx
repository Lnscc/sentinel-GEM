import { lazy, Suspense } from "react";
import { Alert, Box, Link, Typography } from "@mui/material";
import StoryOverview from "./features/stories/StoryOverview";

function ViewUnavailable() {
  return <Alert severity="error">Die Ansicht konnte nicht geladen werden. Bitte lade die Seite erneut.</Alert>;
}

const ExplorePage = lazy(() => import("./features/explore/ExplorePage").catch(() => ({ default: ViewUnavailable })));
const StatisticsPage = lazy(() => import("./features/statistics/StatisticsPage").catch(() => ({ default: ViewUnavailable })));

export default function App() {
  const isExplore = /^\/explore\/?$/.test(window.location.pathname);
  const isStatistics = /^\/statistics\/?$/.test(window.location.pathname);

  return (
    <Box sx={{ display: "flex", flexDirection: "column", height: isExplore || isStatistics ? "100dvh" : "auto", minHeight: "100dvh", minWidth: 0, "@media (min-width:800px) and (min-height:600px)": { height: "100dvh", overflow: "hidden" } }}>
      <Box component="header" sx={{ display: "flex", alignItems: "center", flexWrap: "wrap", columnGap: { xs: 2, sm: 4 }, rowGap: 1, minHeight: 60, px: { xs: 2, sm: 3, md: 4 }, py: 1, bgcolor: "background.paper", borderBottom: 1, borderColor: "divider", flexShrink: 0 }}>
        <Box sx={{ display: "flex", alignItems: "center", gap: 1.5 }}>
          <Box aria-hidden="true" sx={{ display: "grid", placeItems: "center", width: 28, height: 28, borderRadius: "9px", bgcolor: "primary.main", color: "common.white", fontWeight: 800 }}>S</Box>
          <Typography sx={{ fontWeight: 800 }}>Sentinel GEM</Typography>
        </Box>
        <Box component="nav" aria-label="Hauptnavigation" sx={{
          display: "flex",
          flexWrap: "wrap",
          gap: 0.5,
          "& a": {
            display: "inline-flex",
            alignItems: "center",
            justifyContent: "center",
            minHeight: 44,
            px: 1.75,
            borderRadius: 1,
            color: "text.secondary",
            fontSize: "0.875rem",
            fontWeight: 700,
            "&:hover": { bgcolor: "action.hover", color: "text.primary" },
            "&[aria-current='page']": { bgcolor: "primary.main", color: "primary.contrastText" },
            "&:focus-visible": { outline: "2px solid", outlineColor: "primary.dark", outlineOffset: 2 },
          },
        }}>
          <Link href="/" underline="none" aria-current={!isExplore && !isStatistics ? "page" : undefined}>Lagebild</Link>
          <Link href="/explore" underline="none" aria-current={isExplore ? "page" : undefined}>Explore</Link>
          <Link href="/statistics" underline="none" aria-current={isStatistics ? "page" : undefined}>Statistik</Link>
        </Box>
        <Typography variant="caption" color="text.secondary">Daten der letzten sieben Tage</Typography>
      </Box>
      <Suspense fallback={<Box role="status" sx={{ p: 3 }}>Ansicht wird geladen …</Box>}>
        {isStatistics ? <StatisticsPage /> : isExplore ? <ExplorePage /> : <StoryOverview />}
      </Suspense>
    </Box>
  );
}
