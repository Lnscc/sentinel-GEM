import { useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { flushSync } from "react-dom";
import { createRoot, type Root } from "react-dom/client";
import { Alert, Box } from "@mui/material";
import { Map as MapLibreMap, Marker, NavigationControl, setWorkerUrl, type GeoJSONSource } from "maplibre-gl";
import "maplibre-gl/dist/maplibre-gl.css";
import workerUrl from "maplibre-gl/dist/maplibre-gl-worker.mjs?worker&url";
import { ClusterMapMarker, StoryMapMarker } from "./MapMarkers";
import createMapMarkerLoader from "./mapMarkerLoader";
import type { StoryMapMarkerData, StoryMapPosition } from "./mapTypes";

setWorkerUrl(workerUrl);
const SOURCE = "stories";
const CLUSTERS = "story-cluster-hit-area";
const POINTS = "story-point-hit-area";
const CLUSTER_RADIUS = 64;
// MapLibre buffers clustered tiles by their radius. Stay inside that buffer at tile boundaries.
const MARKER_PADDING = 60;
const MARKER_UPDATE_MS = 60;

function hasValidLocation(position: StoryMapPosition) {
  return Number.isFinite(position.latitude) && Number.isFinite(position.longitude)
    && Math.abs(position.latitude) <= 90 && Math.abs(position.longitude) <= 180;
}

type MarkerLoader = ReturnType<typeof createMapMarkerLoader>;
type RenderedMarker = { marker: Marker; root: Root; identity: string; signature: string; clusterId?: number; loader: MarkerLoader; members: { id: string; coordinates: [number, number] }[] };

function remainsLocated(marker: RenderedMarker, coordinates: Map<string, [number, number]>) {
  return marker.members.every((member) => {
    const current = coordinates.get(member.id);
    return current?.[0] === member.coordinates[0] && current[1] === member.coordinates[1];
  });
}

function createMarker(content: ReactNode, coordinates: [number, number], anchor?: "bottom") {
  const element = document.createElement("div");
  element.inert = true;
  const root = createRoot(element);
  flushSync(() => root.render(content));
  return { marker: new Marker({ element, anchor }).setLngLat(coordinates), root };
}

function removeMarkers(markers: RenderedMarker[]) {
  markers.forEach(({ marker, root }) => { marker.remove(); queueMicrotask(() => root.unmount()); });
}

export type MapBounds = { west: number; south: number; east: number; north: number };
type Props = { positions: StoryMapPosition[]; initialMarkers?: StoryMapMarkerData[]; selectedId?: string; initialBounds?: MapBounds; worldViewReset: number; onSelect: (id: string) => void; onBoundsChange: (bounds: MapBounds) => void; onInitializationSettled?: () => void };

function cameraPosition(map: MapLibreMap) {
  const center = map.getCenter();
  return JSON.stringify([center.lng, center.lat, map.getZoom()]);
}

function normalizeLongitude(value: number) {
  return ((value + 180) % 360 + 360) % 360 - 180;
}

function normalizeBounds(bounds: MapBounds): MapBounds {
  if (bounds.east - bounds.west >= 360) return { ...bounds, west: -180, east: 180 };
  return { ...bounds, west: normalizeLongitude(bounds.west), east: normalizeLongitude(bounds.east) };
}

export default function LiveMap({ positions, initialMarkers, selectedId, initialBounds, worldViewReset, onSelect, onBoundsChange, onInitializationSettled }: Props) {
  const container = useRef<HTMLDivElement>(null);
  const mapRef = useRef<MapLibreMap>(null);
  const globalCamera = useRef<string | undefined>(undefined);
  const resetting = useRef(false);
  const markersRef = useRef<RenderedMarker[]>([]);
  const removeRenderedMarkersRef = useRef(removeMarkers);
  const renderVersion = useRef(0);
  const awaitingSource = useRef(true);
  const markerLoader = useRef<MarkerLoader | null>(null);
  const renderMarkersRef = useRef<(() => Promise<void>) | null>(null);
  const selectedIdRef = useRef(selectedId);
  selectedIdRef.current = selectedId;
  const [markerError, setMarkerError] = useState<string>();
  const [markersLoading, setMarkersLoading] = useState(false);
  const [initializationError, setInitializationError] = useState<string>();
  const dataRef = useRef<GeoJSON.FeatureCollection<GeoJSON.Point>>({ type: "FeatureCollection", features: [] });
  const locatedPositions = useMemo(() => positions.filter(hasValidLocation), [positions]);
  const storyCoordinates = useMemo(() => new Map(locatedPositions.map(
    ({ id, longitude, latitude }) => [id, [longitude, latitude] as [number, number]],
  )), [locatedPositions]);
  const storyCoordinatesRef = useRef(storyCoordinates);
  const data = useMemo<GeoJSON.FeatureCollection<GeoJSON.Point>>(() => ({
    type: "FeatureCollection",
    features: locatedPositions.map((position) => ({
      type: "Feature",
      geometry: { type: "Point", coordinates: [position.longitude, position.latitude] },
      properties: { storyId: position.id },
    })),
  }), [locatedPositions]);

  useEffect(() => {
    if (!container.current) return;
    let map: MapLibreMap;
    try { map = new MapLibreMap({
      container: container.current,
      style: import.meta.env.VITE_MAP_STYLE_URL || "https://tiles.openfreemap.org/styles/liberty",
      center: [0, 20],
      zoom: 1.2,
      minZoom: 1,
      bounds: initialBounds ? [[initialBounds.west, initialBounds.south], [initialBounds.east, initialBounds.north]] : undefined,
    }); } catch (reason: unknown) {
      setInitializationError(reason instanceof Error ? reason.message : "Unbekannter Fehler");
      onInitializationSettled?.();
      return () => markerLoader.current?.abort();
    }
    let initializationSettled = false;
    const finishInitialization = (error?: { message: string }) => {
      if (initializationSettled) return;
      initializationSettled = true;
      if (error) setInitializationError(error.message);
      onInitializationSettled?.();
    };
    map.on("error", (event) => finishInitialization(event.error));
    mapRef.current = map;
    awaitingSource.current = true;
    const visibility = new IntersectionObserver((entries) => {
      for (const { target, isIntersecting } of entries) (target as HTMLElement).inert = !isIntersecting;
    }, { root: container.current });
    const removeRenderedMarkers = (markers: RenderedMarker[]) => {
      markers.forEach(({ marker }) => visibility.unobserve(marker.getElement()));
      removeMarkers(markers);
    };
    removeRenderedMarkersRef.current = removeRenderedMarkers;
    const initialCamera = cameraPosition(map);
    globalCamera.current = initialBounds ? undefined : cameraPosition(map);
    map.addControl(new NavigationControl({ showCompass: false }), "top-right");
    map.getCanvas().setAttribute("aria-label", "Interaktive Weltkarte der aktuellen Ereignisse");
    let lastCamera = initialCamera;
    // Resizing also emits moveend; keep the selected story and filter on rotation.
    map.on("resize", () => { lastCamera = cameraPosition(map); });
    const reportBounds = () => {
      const camera = cameraPosition(map);
      const unchanged = camera === lastCamera;
      lastCamera = camera;
      if (resetting.current || camera === globalCamera.current || unchanged) return;
      globalCamera.current = undefined;
      const bounds = map.getBounds();
      onBoundsChange(normalizeBounds({ west: bounds.getWest(), south: bounds.getSouth(), east: bounds.getEast(), north: bounds.getNorth() }));
    };

    let lastQuery: { loader: MarkerLoader; key: string } | undefined;
    const clusterLeaves = new Map<number, Promise<string[]>>();
    const renderMarkers = async () => {
      const source = map.getSource(SOURCE) as GeoJSONSource | undefined;
      const loader = markerLoader.current;
      if (!source || !loader) return;
      if (awaitingSource.current) {
        if (!map.isSourceLoaded(SOURCE)) return;
        awaitingSource.current = false;
      }
      // A loaded clustered source confirms worker/style readiness, including the empty early mount.
      finishInitialization();
      if (!dataRef.current.features.length) {
        removeRenderedMarkers(markersRef.current);
        markersRef.current = [];
        lastQuery = undefined;
        clusterLeaves.clear();
        return;
      }
      const { clientWidth, clientHeight } = map.getCanvas();
      const { lng: centerLongitude } = map.getCenter();
      // Rendered-feature queries omit points in the tile buffer beyond the tile edge.
      const features = map.querySourceFeatures(SOURCE);
      const unique = new Map<string, { feature: (typeof features)[number]; coordinates: [number, number]; visible: boolean }>();
      for (const feature of features) {
        if (feature.geometry.type !== "Point") continue;
        const isCluster = !!feature.properties.cluster;
        const coordinates = isCluster
          ? feature.geometry.coordinates as [number, number]
          : storyCoordinatesRef.current.get(String(feature.properties.storyId));
        if (!coordinates) continue;
        const [longitude, latitude] = coordinates;
        const { x, y } = map.project([centerLongitude + normalizeLongitude(longitude - centerLongitude), latitude]);
        if (x < -MARKER_PADDING || x > clientWidth + MARKER_PADDING || y < -MARKER_PADDING || y > clientHeight + MARKER_PADDING) continue;
        const id = isCluster ? `cluster-${feature.properties.cluster_id}` : `story-${feature.properties.storyId}`;
        if (!unique.has(id)) unique.set(id, { feature, coordinates, visible: x >= 0 && x <= clientWidth && y >= 0 && y <= clientHeight });
      }
      const key = JSON.stringify([selectedIdRef.current, [...unique.keys()].sort().map((id) => [id, unique.get(id)?.coordinates])]);
      if (lastQuery?.loader === loader && lastQuery.key === key) return;
      if (lastQuery?.loader !== loader) clusterLeaves.clear();
      lastQuery = { loader, key };
      const version = ++renderVersion.current;
      const created: RenderedMarker[] = [];
      try {
        const entries = await Promise.all([...unique.values()].sort((left, right) => Number(right.visible) - Number(left.visible)).map(async ({ feature, coordinates }) => {
          if (feature.properties.cluster) {
            const clusterId = Number(feature.properties.cluster_id);
            const leaves = clusterLeaves.get(clusterId) ?? source.getClusterLeaves(clusterId, 3, 0)
              .then((features) => features.map((leaf) => String(leaf.properties?.storyId)));
            clusterLeaves.set(clusterId, leaves);
            return { feature, coordinates, clusterId, ids: await leaves };
          }
          return { feature, coordinates, clusterId: undefined, ids: [String(feature.properties.storyId)] };
        }));
        if (version !== renderVersion.current) return;
        loader.retain(entries.flatMap(({ ids }) => ids));
        const renderLoaded = () => {
          if (version !== renderVersion.current) return;
          const details = loader.cache;
          const previous = new Map(markersRef.current.map((marker) => [marker.identity, marker]));
          const markerFor = (content: ReactNode, coordinates: [number, number], identity: string, signature: string, ids: string[], clusterId?: number) => {
            const existing = previous.get(identity);
            if (existing) {
              if (existing.signature !== signature || existing.loader !== loader || existing.clusterId !== clusterId) {
                flushSync(() => existing.root.render(content));
                existing.signature = signature;
                existing.clusterId = clusterId;
              }
              existing.loader = loader;
              return existing;
            }
            const anchor = clusterId === undefined ? "bottom" : undefined;
            const members = ids.map((id) => ({ id, coordinates: storyCoordinatesRef.current.get(id)! }));
            const marker = { ...createMarker(content, coordinates, anchor), identity, signature, clusterId, loader, members };
            created.push(marker);
            return marker;
          };
          const next = entries.map(({ feature, coordinates, clusterId, ids }) => {
            const identity = clusterId === undefined
              ? JSON.stringify(["story", ids[0], coordinates])
              : JSON.stringify(["cluster", coordinates, feature.properties.point_count, feature.properties.point_count_abbreviated, [...ids].sort()]);
            if (!details.has(ids[0])) return previous.get(identity) ?? null;
            if (clusterId !== undefined) {
              const imageUrls = ids.map((id) => details.get(id)?.imageUrl);
              return markerFor(
                <ClusterMapMarker
                  imageUrls={imageUrls}
                  count={String(feature.properties.point_count_abbreviated)}
                  onClick={async () => {
                    if (loader !== markerLoader.current) return;
                    try {
                      const zoom = await source.getClusterExpansionZoom(clusterId);
                      if (loader === markerLoader.current) map.easeTo({ center: coordinates, zoom });
                    } catch (reason: unknown) {
                      if (loader === markerLoader.current) setMarkerError(reason instanceof Error ? reason.message : "Unbekannter Fehler");
                    }
                  }}
                />,
                coordinates,
                identity,
                JSON.stringify(["cluster", coordinates, feature.properties.point_count, feature.properties.point_count_abbreviated, imageUrls]),
                ids,
                clusterId,
              );
            }
            const detail = details.get(ids[0]);
            if (!detail) return null;
            const selected = detail.id === selectedIdRef.current;
            return markerFor(
              <StoryMapMarker title={detail.title || "Unbenanntes Ereignis"} imageUrl={detail.imageUrl} selected={selected} onClick={() => onSelect(detail.id)} />,
              coordinates,
              identity,
              JSON.stringify(["story", coordinates, detail, selected]),
              ids,
            );
          });
          // A different full-map cluster can still contain the same valid preview stories.
          // Keep that one existing presentation until a primary response (including []) is ready.
          const waitingForPrimary = entries.length > 0 && !entries.some(({ ids }) => details.has(ids[0]));
          const rendered = new Set(waitingForPrimary
            ? markersRef.current.filter((marker) => next.includes(marker)
              || (marker.loader !== loader && marker.loader.seeded && remainsLocated(marker, storyCoordinatesRef.current)))
            : next.filter((marker): marker is RenderedMarker => marker !== null));
          for (const entry of created) {
            entry.marker.addTo(map);
            visibility.observe(entry.marker.getElement());
          }
          created.length = 0;
          removeRenderedMarkers(markersRef.current.filter((entry) => !rendered.has(entry)));
          markersRef.current = [...rendered];
        };
        const primary = entries.map(({ ids }) => ids[0]);
        const additional = entries.flatMap(({ ids }) => ids.slice(1));
        const missing = primary.filter((id) => !loader.cache.has(id));
        setMarkersLoading(missing.length > 0);
        renderLoaded();
        // Every visible cluster can start its first actual picture before extra preview metadata.
        await loader.load(missing, renderLoaded);
        if (version !== renderVersion.current) return;
        renderLoaded();
        setMarkersLoading(false);
        await loader.load(additional, renderLoaded);
        if (version !== renderVersion.current) return;
        renderLoaded();
        setMarkerError(undefined);
      } catch (reason: unknown) {
        removeRenderedMarkers(created);
        if (version === renderVersion.current) {
          setMarkersLoading(false);
          lastQuery = undefined;
          setMarkerError(reason instanceof Error ? reason.message : "Unbekannter Fehler");
        }
      }
    };
    renderMarkersRef.current = renderMarkers;

    let renderTimer: number | undefined;
    const scheduleMarkers = () => {
      if (renderTimer !== undefined) return;
      renderTimer = window.setTimeout(() => {
        renderTimer = undefined;
        void renderMarkers();
      }, MARKER_UPDATE_MS);
    };

    map.on("load", () => {
      map.addSource(SOURCE, { type: "geojson", cluster: true, clusterMaxZoom: 10, clusterRadius: CLUSTER_RADIUS, data: dataRef.current });
      map.addLayer({ id: CLUSTERS, type: "circle", source: SOURCE, filter: ["has", "point_count"], paint: { "circle-opacity": 0, "circle-radius": 1 } });
      map.addLayer({ id: POINTS, type: "circle", source: SOURCE, filter: ["!", ["has", "point_count"]], paint: { "circle-opacity": 0, "circle-radius": 1 } });
      map.on("render", scheduleMarkers);
      map.on("moveend", reportBounds);
      if (cameraPosition(map) !== initialCamera) reportBounds();
      scheduleMarkers();
    });
    return () => {
      renderVersion.current++;
      window.clearTimeout(renderTimer);
      visibility.disconnect();
      markerLoader.current?.abort();
      markerLoader.current = null;
      renderMarkersRef.current = null;
      removeMarkers(markersRef.current);
      markersRef.current = [];
      mapRef.current = null;
      map.remove();
    };
  }, [onBoundsChange, onSelect, onInitializationSettled]);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || worldViewReset === 0) return;
    resetting.current = true;
    map.stop();
    map.jumpTo({ center: [0, 20], zoom: 1.2, bearing: 0, pitch: 0 });
    globalCamera.current = cameraPosition(map);
    resetting.current = false;
  }, [worldViewReset]);

  useEffect(() => {
    // Map events must see committed positions and their matching loader generation.
    dataRef.current = data;
    storyCoordinatesRef.current = storyCoordinates;
    // Validate against authoritative positions immediately, before asynchronous worker/metadata work.
    const removed = markersRef.current.filter((marker) => !remainsLocated(marker, storyCoordinates));
    removeRenderedMarkersRef.current(removed);
    markersRef.current = markersRef.current.filter((marker) => !removed.includes(marker));
    renderVersion.current++;
    awaitingSource.current = true;
    markerLoader.current?.abort();
    markerLoader.current = createMapMarkerLoader(initialMarkers);
    setMarkerError(undefined);
    setMarkersLoading(data.features.length > 0 && !initialMarkers);
    (mapRef.current?.getSource(SOURCE) as GeoJSONSource | undefined)?.setData(dataRef.current);
    if (!dataRef.current.features.length) queueMicrotask(() => void renderMarkersRef.current?.());
  }, [data, storyCoordinates, initialMarkers]);

  useEffect(() => { void renderMarkersRef.current?.(); }, [selectedId]);

  return <>
    <Box ref={container} style={{ position: "absolute", inset: 0 }} sx={{ fontFamily: "inherit", "@media (pointer:coarse)": { "& .maplibregl-ctrl-group button": { width: 44, height: 44 } } }} />
    {markersLoading && <Box role="status" sx={{ position: "absolute", bottom: 16, left: 16, right: 56, zIndex: 2, bgcolor: "background.paper", borderRadius: 1, px: 2, py: 1 }}>Kartenbilder werden aktualisiert …</Box>}
    {markerError && <Alert severity="error" sx={{ position: "absolute", bottom: 16, left: 16, right: 56, zIndex: 2 }}>Die Kartenbilder konnten nicht geladen werden. {markerError}</Alert>}
    {initializationError && <Alert severity="error" sx={{ position: "absolute", bottom: 16, left: 16, right: 56, zIndex: 2 }}>Die Karte konnte nicht vorbereitet werden. {initializationError}</Alert>}
  </>;
}
