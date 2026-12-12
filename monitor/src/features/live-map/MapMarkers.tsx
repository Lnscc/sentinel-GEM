import { useEffect, useRef, useState, type CSSProperties, type MouseEvent } from "react";
import useMapThumbnail from "./useMapThumbnail";

const buttonStyle: CSSProperties = { position: "relative", padding: 0, border: 0, background: "transparent", cursor: "pointer" };

function thumbnailUrl(value: string | null | undefined) {
  return value && /^\/api\/articles\/[1-9]\d*\/thumbnail\?v=[a-f0-9]{64}$/.test(value) ? value : undefined;
}

function useVisibleMarker() {
  const ref = useRef<HTMLButtonElement>(null);
  const [visible, setVisible] = useState(false);
  useEffect(() => {
    if (!ref.current) return;
    if (typeof IntersectionObserver === "undefined") { setVisible(true); return; }
    const observer = new IntersectionObserver(([entry]) => setVisible(entry.isIntersecting));
    observer.observe(ref.current);
    return () => observer.disconnect();
  }, []);
  return { ref, visible };
}

function ImageCard({ url, enabled, priority = 0, onSettled, offset = 0, selected = false }: {
  url?: string | null; enabled: boolean; priority?: number; onSettled?: (settled: boolean) => void; offset?: number; selected?: boolean;
}) {
  const src = thumbnailUrl(url);
  const image = useMapThumbnail(src, enabled, priority);
  useEffect(() => {
    if (enabled && image.settled) onSettled?.(true);
  }, [enabled, image.settled, onSettled]);
  return (
    <span className="live-map-marker__image" style={{
      position: "absolute", right: offset, bottom: offset * .75, display: "block", width: 82, height: 50,
      overflow: "hidden", boxSizing: "border-box", border: `3px solid ${selected ? "#e18212" : "white"}`,
      borderRadius: 13, background: "linear-gradient(135deg, #d7e4de, #a8c4b7)",
      boxShadow: selected ? "0 0 0 4px rgba(225, 130, 18, .24), 0 5px 14px rgba(11, 71, 52, .28)" : "0 5px 14px rgba(11, 71, 52, .28)",
      opacity: offset === 16 ? .75 : offset === 8 ? .9 : 1,
    }}>
      <span className="live-map-marker__placeholder" aria-hidden="true" style={{ display: "grid", placeItems: "center", width: "100%", height: "100%", color: "rgba(255,255,255,.8)", fontSize: 22 }}>▧</span>
      {image.src && <img key={image.src} src={image.src} data-source={src} alt="" decoding="async" onError={(event) => { event.currentTarget.hidden = true; }} style={{ position: "absolute", inset: 0, width: "100%", height: "100%", objectFit: "cover" }} />}
    </span>
  );
}

function click(handler: () => void) {
  return (event: MouseEvent<HTMLButtonElement>) => {
    event.stopPropagation();
    handler();
  };
}

export function StoryMapMarker({ title, imageUrl, selected, onClick }: { title: string; imageUrl?: string | null; selected: boolean; onClick: () => void }) {
  const color = selected ? "#e18212" : "#13795b";
  const { ref, visible } = useVisibleMarker();
  return (
    <button ref={ref} type="button" className={`live-map-marker live-map-marker--story${selected ? " is-selected" : ""}`} aria-label={`Ereignis: ${title}`} onClick={click(onClick)} style={{ ...buttonStyle, width: 82, height: 60 }}>
      <span aria-hidden="true" style={{ position: "absolute", left: 33, bottom: 1, width: 17, height: 17, boxSizing: "border-box", border: `3px solid ${selected ? color : "white"}`, borderTop: 0, borderLeft: 0, background: color, transform: "rotate(45deg)", boxShadow: "3px 3px 6px rgba(11, 71, 52, .18)" }} />
      <ImageCard url={imageUrl} enabled={visible} selected={selected} />
    </button>
  );
}

export function ClusterMapMarker({ imageUrls, count, onClick }: { imageUrls: (string | null | undefined)[]; count: string; onClick: () => void }) {
  const cards = [...imageUrls.slice(0, 3), ...Array(Math.max(0, 3 - imageUrls.length))].reverse();
  const primaryIndex = cards.map((url) => Boolean(thumbnailUrl(url))).lastIndexOf(true);
  const [primarySettled, setPrimarySettled] = useState(false);
  const { ref, visible } = useVisibleMarker();
  useEffect(() => setPrimarySettled(false), [cards[primaryIndex]]);
  return (
    <button ref={ref} type="button" className="live-map-marker live-map-marker--cluster" aria-label={`Cluster mit ${count} Ereignissen`} onClick={click(onClick)} style={{ ...buttonStyle, width: 100, height: 70 }}>
      {cards.map((url, index) => <ImageCard key={index} url={url} enabled={visible && (index === primaryIndex || primarySettled)} priority={index === primaryIndex ? 0 : 1} onSettled={index === primaryIndex ? setPrimarySettled : undefined} offset={16 - index * 8} />)}
      <span className="live-map-marker__count" style={{ position: "absolute", zIndex: 2, right: -7, bottom: -8, display: "grid", placeItems: "center", minWidth: 30, height: 30, padding: "0 7px", boxSizing: "border-box", color: "white", background: "#0c5e46", border: "3px solid white", borderRadius: 999, boxShadow: "0 3px 9px rgba(11, 71, 52, .25)", fontSize: 12, fontWeight: 850 }}>{count}</span>
    </button>
  );
}
