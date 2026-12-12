import { useEffect, useState } from "react";
import createMapImageLoader, { type MapImage } from "./mapImageLoader";

const images = createMapImageLoader();

export default function useMapThumbnail(url: string | undefined, enabled: boolean, priority: number) {
  const [image, setImage] = useState<MapImage & { url?: string }>({ settled: false });
  useEffect(() => {
    if (!enabled || !url) { setImage({ settled: false }); return; }
    return images.subscribe(url, priority, (next) => setImage({ ...next, url }));
  }, [url, enabled, priority]);
  return image.url === url && enabled ? image : { settled: !url };
}
