
export function subscribeNativeEvents(handler: (env: NativeEventEnvelope) => void): () => void {
  window.__onRaotrEvent = (rawJson: string) => {
    try {
      const parsed = JSON.parse(rawJson) as NativeEventEnvelope;
      handler(parsed);
    } catch {
      // Ignore malformed chunk
    }
  };
  return () => {
    window.__onRaotrEvent = undefined;
  };
}
