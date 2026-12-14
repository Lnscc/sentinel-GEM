import { useEffect, useRef, useState } from "react";
import type { MapBounds } from "../live-map/LiveMap";
import type { StoryPage } from "./storyTypes";
import type { CountryOption, StoryFilterValues } from "./StoryFilters";

const PAGE_SIZE = 100;
const REFRESH_INTERVAL_MS = 60_000;
const SEARCH_DEBOUNCE_MS = 300;

export default function useStories(filters: StoryFilterValues, mapBounds?: MapBounds, onResponseHeaders?: () => void) {
  const queryValue = filters.query.trim();
  const bounds = mapBounds && [mapBounds.west, mapBounds.south, mapBounds.east, mapBounds.north]
    .map((value) => Number(value.toFixed(5))).join(",");
  const visibleScope = JSON.stringify([filters.hours, queryValue, filters.country.trim(), bounds]);
  const [page, setPage] = useState<StoryPage>();
  const [debouncedQuery, setDebouncedQuery] = useState(queryValue);
  const [error, setError] = useState<string>();
  const [isLoading, setIsLoading] = useState(false);
  const [lastLoadedAt, setLastLoadedAt] = useState<Date>();
  const [countries, setCountries] = useState<CountryOption[]>([]);
  const [countriesRequested, setCountriesRequested] = useState(Boolean(filters.country));
  const needsCountries = countriesRequested || Boolean(filters.country);
  const [refreshKey, setRefreshKey] = useState(0);
  const pageScope = useRef<string | undefined>(undefined);
  const pageCache = useRef<{ scope: string; page: StoryPage } | undefined>(undefined);

  const [countriesError, setCountriesError] = useState<string>();
  useEffect(() => {
    if (!needsCountries) return;
    const controller = new AbortController();
    setCountriesError(undefined);
    fetch("/api/stories/countries", { signal: controller.signal })
      .then((response) => {
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        return response.json() as Promise<CountryOption[]>;
      })
      .then((next) => {
        if (!controller.signal.aborted) setCountries(next.sort((a, b) => a.name.localeCompare(b.name, "de")));
      })
      .catch(() => {
        if (!controller.signal.aborted) setCountriesError("Die Länder konnten nicht geladen werden.");
      });
    return () => controller.abort();
  }, [needsCountries, refreshKey]);

  useEffect(() => {
    const interval = window.setInterval(() => setRefreshKey((key) => key + 1), REFRESH_INTERVAL_MS);
    return () => window.clearInterval(interval);
  }, []);

  useEffect(() => {
    if (queryValue === debouncedQuery) return;
    const timeout = window.setTimeout(() => setDebouncedQuery(queryValue), SEARCH_DEBOUNCE_MS);
    return () => window.clearTimeout(timeout);
  }, [debouncedQuery, queryValue]);

  useEffect(() => {
    setError(undefined);
    setPage(pageScope.current === visibleScope ? pageCache.current?.page : undefined);
  }, [visibleScope]);

  useEffect(() => {
    if (debouncedQuery !== queryValue) {
      setIsLoading(true);
      return;
    }
    const controller = new AbortController();
    const query = new URLSearchParams({ offset: "0", limit: String(PAGE_SIZE), sort: "priority", direction: "desc", hours: filters.hours });
    if (debouncedQuery) query.set("q", debouncedQuery);
    if (filters.country.trim()) query.set("country", filters.country.trim());
    if (bounds) query.set("bounds", bounds);
    const scope = JSON.stringify([filters.hours, debouncedQuery, filters.country.trim(), bounds]);

    setIsLoading(true);
    setError(undefined);
    fetch(`/api/stories?${query}`, { signal: controller.signal })
      .then((response) => {
        if (!controller.signal.aborted) onResponseHeaders?.();
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        return response.json() as Promise<StoryPage>;
      })
      .then((nextPage) => {
        if (controller.signal.aborted) return;
        pageScope.current = scope;
        pageCache.current = { scope, page: nextPage };
        setPage(nextPage);
        setLastLoadedAt(new Date());
      })
      .catch((reason: unknown) => {
        if (!controller.signal.aborted) {
          if (pageScope.current !== scope) setPage(undefined);
          setError(reason instanceof Error ? reason.message : "Unbekannter Fehler");
        }
      })
      .finally(() => { if (!controller.signal.aborted) setIsLoading(false); });

    return () => controller.abort();
  }, [bounds, debouncedQuery, filters.hours, filters.country, onResponseHeaders, queryValue, refreshKey]);

  return { page: pageScope.current === visibleScope ? page : undefined,
    countries, countriesError, loadCountries: () => setCountriesRequested(true), error, isLoading, lastLoadedAt, refreshKey, refresh: () => setRefreshKey((key) => key + 1) };
}
