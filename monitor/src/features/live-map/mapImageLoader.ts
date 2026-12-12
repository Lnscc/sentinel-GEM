export type MapImage = { src?: string; settled: boolean };
type Listener = (image: MapImage) => void;
type Entry = {
  url: string;
  priority: number;
  controller: AbortController;
  listeners: Set<Listener>;
  image: MapImage;
  active: boolean;
};

/** Bound cold requests and prefer every visible marker's first preview. */
export default function createMapImageLoader(limit = 4) {
  const entries = new Map<string, Entry>();
  let active = 0;
  const release = (entry: Entry) => {
    if (entry.active) { entry.active = false; active--; }
  };
  const drain = () => {
    const queued = [...entries.values()].filter((entry) => !entry.active && !entry.image.settled)
      .sort((left, right) => left.priority - right.priority);
    for (const entry of queued) {
      if (active >= limit) break;
      entry.active = true;
      active++;
      void fetch(entry.url, { signal: entry.controller.signal })
        .then(async (response) => {
          if (!response.ok) throw new Error(`HTTP ${response.status}`);
          const blob = await response.blob();
          if (entry.controller.signal.aborted) return;
          entry.image = { src: URL.createObjectURL(blob), settled: true };
          entry.listeners.forEach((listener) => listener(entry.image));
        })
        .catch(() => {
          if (entry.controller.signal.aborted) return;
          entry.image = { settled: true };
          entry.listeners.forEach((listener) => listener(entry.image));
        })
        .finally(() => { release(entry); drain(); });
    }
  };
  return {
    subscribe(url: string, priority: number, listener: Listener) {
      let entry = entries.get(url);
      if (!entry) {
        entry = { url, priority, controller: new AbortController(), listeners: new Set(), image: { settled: false }, active: false };
        entries.set(url, entry);
      }
      entry.priority = Math.min(entry.priority, priority);
      entry.listeners.add(listener);
      listener(entry.image);
      drain();
      return () => {
        entry.listeners.delete(listener);
        if (entry.listeners.size) return;
        entry.controller.abort();
        if (entry.image.src) URL.revokeObjectURL(entry.image.src);
        entries.delete(url);
        release(entry);
        drain();
      };
    },
  };
}
