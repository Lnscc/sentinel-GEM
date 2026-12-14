import { lazy, Suspense, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { Alert, Box, Paper, Stack, Typography } from "@mui/material";
import StoryEventList from "./StoryEventList";
import type { MapBounds } from "../live-map/LiveMap";
import useMapPositions from "../live-map/useMapPositions";
import StoryDetails from "./StoryDetails";
import StoryFilters, { DEFAULT_FILTERS, type StoryFilterValues } from "./StoryFilters";
import { readLagebildUrl } from "./lagebildUrlState";
import useLagebildUrlSync from "./useLagebildUrlSync";
import useStories from "./useStories";

function MapUnavailable({ onInitializationSettled }: { onInitializationSettled?: () => void }) {
  useEffect(() => { onInitializationSettled?.(); }, [onInitializationSettled]);
  return <Alert severity="error">Die Karte konnte nicht geladen werden. Die Ereignisliste bleibt verfügbar.</Alert>;
}

const LiveMap = lazy(() => import("../live-map/LiveMap").catch(() => ({ default: MapUnavailable })));

export default function StoryOverview() {
  const [initialUrlState] = useState(() => readLagebildUrl(window.location.search));
  const [filters, setFilters] = useState(initialUrlState.filters);
  const [selectedId, setSelectedId] = useState<string | undefined>(initialUrlState.selectedId);
  const [mapBounds, setMapBounds] = useState<MapBounds | undefined>(initialUrlState.mapBounds);
  const [worldViewReset, setWorldViewReset] = useState(0);
  const panelRef = useRef<HTMLElement>(null);
  const listRef = useRef<HTMLDivElement>(null);
  const returnPosition = useRef<{ top: number; listTop: number; id: string } | undefined>(undefined);
  const mapPreload = useRef<AbortController | undefined>(undefined);
  const [mapPrepared, setMapPrepared] = useState(false);
  const [mapInitializationSettled, setMapInitializationSettled] = useState(false);
  const finishMapInitialization = useCallback(() => setMapInitializationSettled(true), []);
  const listHeadersReceived = useRef(false);
  const prioritizeStories = useCallback(() => {
    listHeadersReceived.current = true;
    mapPreload.current?.abort();
  }, []);
  const { page, countries, countriesError, loadCountries, error, isLoading, lastLoadedAt, refreshKey, refresh } = useStories(filters, mapBounds, prioritizeStories);
  useEffect(() => {
    const href = document.querySelector<HTMLMetaElement>('meta[name="live-map-module"]')?.content;
    const saveData = (navigator as Navigator & { connection?: { saveData?: boolean } }).connection?.saveData;
    if (!href || saveData || initialUrlState.selectedId || listHeadersReceived.current) return;
    const controller = new AbortController();
    mapPreload.current = controller;
    const preload = () => {
      // Stop speculation at the response headers so the Story body owns the bandwidth.
      void fetch(href, { priority: "low", signal: controller.signal })
        .then(async (response) => {
          if (!response.ok) return;
          await response.arrayBuffer();
          if (!controller.signal.aborted && !listHeadersReceived.current) setMapPrepared(true);
        }).catch(() => undefined);
    };
    if (typeof window.requestIdleCallback === "function") {
      const idle = window.requestIdleCallback(preload);
      return () => { window.cancelIdleCallback(idle); controller.abort(); };
    }
    const timeout = window.setTimeout(preload, 0);
    return () => { window.clearTimeout(timeout); controller.abort(); };
  }, []);
  const [mapEnabled, setMapEnabled] = useState(false);
  useEffect(() => {
    if (page || error || lastLoadedAt) {
      prioritizeStories();
      setMapEnabled(true);
    }
  }, [page, error, lastLoadedAt, prioritizeStories]);
  const previews = useMemo(() => (page?.stories ?? []).flatMap((story) => {
    const preview = story.mapPreview;
    return preview && Number.isFinite(preview.latitude) && Number.isFinite(preview.longitude)
      && Math.abs(preview.latitude) <= 90 && Math.abs(preview.longitude) <= 180
      ? [{ id: story.id, title: story.representativeArticle.title, latitude: preview.latitude,
        longitude: preview.longitude, imageUrl: preview.imageUrl }] : [];
  }), [page]);
  const positionsEnabled = mapEnabled && (previews.length === 0 || mapInitializationSettled);
  const mapData = useMapPositions(filters, refreshKey, positionsEnabled, previews);

  useLagebildUrlSync({ filters, mapBounds, selectedId });

  const select = useCallback((id: string) => {
    returnPosition.current = { top: window.scrollY, listTop: listRef.current?.scrollTop ?? 0, id };
    setSelectedId(id);
  }, []);
  useLayoutEffect(() => {
    if (selectedId) {
      if (window.innerWidth < 800 || window.innerHeight < 600) {
        panelRef.current?.scrollIntoView({ block: "start" });
        panelRef.current?.querySelector("button")?.focus({ preventScroll: true });
      }
    } else if (returnPosition.current) {
      const { top, listTop, id } = returnPosition.current;
      if (listRef.current) listRef.current.scrollTop = listTop;
      document.getElementById(`story-${id}`)?.focus({ preventScroll: true });
      window.scrollTo({ top });
      returnPosition.current = undefined;
    }
  }, [selectedId]);
  const changeFilters = (next: StoryFilterValues) => {
    returnPosition.current = undefined;
    setSelectedId(undefined);
    setFilters(next);
  };
  const changeBounds = useCallback((bounds: MapBounds) => {
    returnPosition.current = undefined;
    setSelectedId(undefined);
    setMapBounds(bounds);
  }, []);
  const worldView = () => {
    returnPosition.current = undefined;
    setSelectedId(undefined);
    setMapBounds(undefined);
    setWorldViewReset((value) => value + 1);
  };
  const resetFilters = () => { changeFilters(DEFAULT_FILTERS); worldView(); };

  return (
    <Box component="main" sx={{ display: "flex", flexDirection: "column", flex: 1, minWidth: 0, minHeight: 0, px: { xs: 2, lg: 4 }, pt: 2, pb: 3, overflowWrap: "anywhere", "@media (min-width:800px) and (min-height:600px)": { overflow: "hidden" } }}>
      <Stack direction={{ xs: "column", lg: "row" }} spacing={2} sx={{ alignItems: { xs: "stretch", lg: "center" }, mb: 1.5, flexShrink: 0 }}>
        <Box sx={{ minWidth: 150 }}><Typography variant="overline" color="primary.main">Weltweit</Typography><Typography variant="h3">Globales Lagebild</Typography></Box>
        <Box sx={{ flex: 1, minWidth: 0 }}><StoryFilters filters={filters} countries={countries} error={countriesError} onCountriesOpen={loadCountries} onChange={changeFilters} onReset={resetFilters} mapFilterActive={Boolean(mapBounds)} onWorldView={worldView} /></Box>
      </Stack>

      <Paper component="section" aria-label="Globales Lagebild" variant="outlined" sx={{ display: "grid", gridTemplateColumns: "minmax(0, 1fr)", minHeight: 0, overflow: "hidden", borderRadius: 2.5, boxShadow: "0 16px 40px rgba(20,45,34,.09)", "@media (min-width:800px) and (min-height:600px)": { gridTemplateColumns: "minmax(0, 1fr) minmax(300px, 360px)", flex: 1 } }}>
        <Box component="section" aria-label="Weltkarte" sx={{ position: "relative", minWidth: 0, height: "clamp(280px, 50svh, 480px)", bgcolor: "#dbeae3", "@media (min-width:800px) and (min-height:600px)": { height: "auto", minHeight: 0 } }}>
          {(mapPrepared || mapEnabled) && <Suspense fallback={<Box role="status" sx={{ p: 2 }}>Karte wird vorbereitet …</Box>}>
            <LiveMap positions={mapData.positions} initialMarkers={mapData.isPreview ? previews : undefined} selectedId={selectedId} initialBounds={initialUrlState.mapBounds} worldViewReset={worldViewReset} onSelect={select} onBoundsChange={changeBounds} onInitializationSettled={finishMapInitialization} />
          </Suspense>}
          {mapData.isLoading && <Box sx={{ position: "absolute", top: 16, left: 16, right: 64, zIndex: 2, bgcolor: "background.paper", borderRadius: 1, px: 2, py: 1 }} role="status">Vollständige Karte wird geladen …</Box>}
          {mapData.error && <Alert severity="error" sx={{ position: "absolute", top: 16, left: 16, right: 56, zIndex: 2 }}>Die Kartenereignisse konnten nicht geladen werden. {mapData.error}</Alert>}
        </Box>
        <Box component="aside" ref={panelRef} aria-label="Ereignisse und Details" sx={{ display: "flex", flexDirection: "column", minWidth: 0, minHeight: 0, borderTop: 1, borderColor: "divider", overflow: "hidden", "@media (min-width:800px) and (min-height:600px)": { borderTop: 0, borderLeft: 1, borderColor: "divider" } }}>
          {selectedId ? (
            <Box sx={{ minWidth: 0, p: { xs: 2, sm: 2.5 }, "@media (min-width:800px) and (min-height:600px)": { height: "100%", overflow: "auto" } }}><StoryDetails id={selectedId} onBack={() => setSelectedId(undefined)} /></Box>
          ) : (
            <StoryEventList page={page} error={error} isLoading={isLoading} lastLoadedAt={lastLoadedAt} mapFilterActive={Boolean(mapBounds)} onRefresh={refresh} onSelect={select} listRef={listRef} />
          )}
        </Box>
      </Paper>
    </Box>
  );
}
