import type { StoryMapMarkerData } from "./mapTypes";

export default function createMapMarkerLoader(initial: StoryMapMarkerData[] = []) {
  const cache = new Map<string, StoryMapMarkerData | null>(initial.map((marker) => [marker.id, marker]));
  type Request = { ids: string[]; controller: AbortController; promise: Promise<void> };
  const pending = new Map<string, Request>();
  let aborted = false;
  const cancel = (request: Request) => {
    request.controller.abort();
    request.ids.forEach((id) => { if (pending.get(id) === request) pending.delete(id); });
  };

  return {
    cache,
    seeded: initial.length > 0,
    abort: () => { aborted = true; new Set(pending.values()).forEach(cancel); },
    retain(ids: string[]) {
      const needed = new Set(ids);
      new Set(pending.values()).forEach((request) => {
        if (!request.ids.some((id) => needed.has(id))) cancel(request);
      });
    },
    async load(ids: string[], onProgress?: () => void) {
      if (aborted) return cache;
      const unique = [...new Set(ids)];
      const missing = unique.filter((id) => !cache.has(id) && !pending.has(id));
      for (let offset = 0; offset < missing.length; offset += 100) {
        const batch = missing.slice(offset, offset + 100);
        const params = new URLSearchParams({ ids: batch.join(",") });
        const request: Request = { ids: batch, controller: new AbortController(), promise: Promise.resolve() };
        request.promise = fetch(`/api/stories/map-markers?${params}`, { signal: request.controller.signal })
          .then((response) => {
            if (!response.ok) throw new Error(`HTTP ${response.status}`);
            return response.json() as Promise<StoryMapMarkerData[]>;
          })
          .then((markers) => {
            if (aborted || request.controller.signal.aborted) return;
            batch.forEach((id) => cache.set(id, null));
            markers.forEach((marker) => { if (batch.includes(marker.id)) cache.set(marker.id, marker); });
            onProgress?.();
          })
          .finally(() => batch.forEach((id) => { if (pending.get(id) === request) pending.delete(id); }));
        batch.forEach((id) => pending.set(id, request));
      }
      await Promise.all([...new Set(unique.map((id) => pending.get(id)?.promise).filter((request) => request !== undefined))]);
      return cache;
    },
  };
}
