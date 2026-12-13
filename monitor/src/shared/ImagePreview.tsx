import { useState } from "react";

/** Keep the same frame while the source is fetched and the browser decodes it. */
export default function ImagePreview({ src, pending = false, compact = false, placeholderClassName, source, lazy = false }: {
  src?: string; pending?: boolean; compact?: boolean; placeholderClassName: string; source?: string; lazy?: boolean;
}) {
  const [image, setImage] = useState<{ src?: string; status: "loading" | "loaded" | "failed" }>({ src, status: "loading" });
  if (image.src !== src) setImage({ src, status: "loading" });
  const status = !src ? (pending ? "loading" : "unavailable")
    : image.src !== src || image.status === "loading" ? "loading"
    : image.status === "loaded" ? "loaded" : "unavailable";
  function settle(next: "loaded" | "failed") {
    // Ignore events from a source that was replaced while it was loading.
    setImage((current) => current.src === src ? { src, status: next } : current);
  }
  const loading = status === "loading";

  return (
    <>
      {status !== "loaded" && (
        <span className={placeholderClassName} role="img" aria-label={loading ? "Bild wird geladen" : "Kein Bild verfügbar"}
          style={{ position: "absolute", inset: 0, display: "flex", flexDirection: "column", alignItems: "center", justifyContent: "center", gap: compact ? 1 : 6, color: "#285746", fontSize: compact ? 9 : 13, fontWeight: 600, lineHeight: 1.2 }}>
          <span aria-hidden="true" style={{ fontSize: compact ? 18 : 30, lineHeight: 1 }}>{loading ? "◷" : "▧"}</span>
          <span aria-hidden="true">{loading ? (compact ? "Lädt …" : "Bild lädt …") : (compact ? "Kein Bild" : "Kein Bild verfügbar")}</span>
        </span>
      )}
      {src && <img key={src} src={src} data-source={source} alt="" decoding="async" loading={lazy ? "lazy" : undefined}
        hidden={status === "unavailable"} onLoad={() => settle("loaded")} onError={() => settle("failed")}
        style={{ position: "absolute", inset: 0, display: status === "unavailable" ? "none" : "block", opacity: status === "loaded" ? 1 : 0, width: "100%", height: "100%", objectFit: "cover" }} />}
    </>
  );
}
