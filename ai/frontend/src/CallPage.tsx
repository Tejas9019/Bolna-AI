import { useEffect, useRef, useState } from "react";
import { CallbackPanel } from "./CallbackPanel";
import { type Csrf, isRecordingSupported, useVoiceRecorder } from "./useVoiceRecorder";

type CallDetails = {
  url: string;
  phoneNumber: string;
  browserVoiceEnabled: boolean;
};

export function CallPage({ displayName, csrf }: { displayName: string; csrf: Csrf }) {
  const [details, setDetails] = useState<CallDetails>();
  const [loadError, setLoadError] = useState(false);
  const [shareStatus, setShareStatus] = useState("");
  const shareInput = useRef<HTMLInputElement>(null);
  const voice = useVoiceRecorder(csrf);
  const browserAvailable = details?.browserVoiceEnabled && isRecordingSupported();

  useEffect(() => {
    const controller = new AbortController();
    async function load() {
      try {
        const response = await fetch("/call/config", { signal: controller.signal });
        if (response.status === 401) {
          window.location.assign("/login");
          return;
        }
        if (!response.ok) throw new Error("Call options unavailable");
        setDetails(await response.json() as CallDetails);
      } catch {
        if (!controller.signal.aborted) setLoadError(true);
      }
    }
    void load();
    return () => controller.abort();
  }, []);

  async function copy() {
    if (!details) return;
    try {
      await navigator.clipboard.writeText(details.url);
      setShareStatus("Link copied.");
    } catch {
      shareInput.current?.focus();
      shareInput.current?.select();
      setShareStatus("Link selected. Use your device's copy command.");
    }
  }

  return (
    <main className="layout">
      <header className="intro">
        <div className="session-header">
          <p className="brand">Bolna</p>
          <form className="session-actions" method="post" action="/logout">
            {displayName && <p>{displayName}</p>}
            <input type="hidden" name={csrf.parameter} value={csrf.token} />
            <button className="button secondary" type="submit">Sign out</button>
          </form>
        </div>
        <h1>Talk to the voice assistant</h1>
      </header>

      <div className="options">
        {details?.phoneNumber && (
          <section className="panel phone" aria-labelledby="phone-title">
            <h2 id="phone-title">Call by phone</h2>
            <p>Open your dialer to call the agent.</p>
            <a className="button primary" href={"tel:" + details.phoneNumber}>Call agent</a>
            <p className="number">{details.phoneNumber}</p>
          </section>
        )}
        {browserAvailable && (
          <section className="panel browser" aria-labelledby="browser-title">
            <h2 id="browser-title">Speak in your browser</h2>
            <p>Record a message of up to 30 seconds and listen to the reply.</p>
            <button className="button primary" type="button" disabled={voice.busy} onClick={voice.toggle}>
              {voice.recording ? "Stop and send" : "Start recording"}
            </button>
            <p className="status" role="status">{voice.status}</p>
            <audio ref={voice.playback} aria-label="Voice assistant reply" controls hidden={!voice.url}
                   src={voice.url || undefined} />
          </section>
        )}
      </div>

      {!details && <p role="status">{loadError ? "Call options could not be loaded. Refresh to try again."
        : "Loading call options..."}</p>}
      {details && !details.phoneNumber && !browserAvailable && (
        <p role="status">
          {details.browserVoiceEnabled
            ? "This browser cannot record audio. No phone number is configured."
            : "Calling is not configured. Set a phone number or enable browser voice."}
        </p>
      )}

      <CallbackPanel csrf={csrf} />

      {details && (
        <section className="panel share" aria-labelledby="share-title">
          <img className="qr" src="/call/qr.png" width="144" height="144" alt="QR code for this call page" />
          <div className="share-controls">
            <h2 id="share-title">Open on another device</h2>
            <p>Scan the QR code with your phone camera or share the link.</p>
            <div className="link-row">
              <input ref={shareInput} aria-label="Call page link" readOnly type="url" value={details.url} />
              <button className="button secondary" type="button" onClick={copy}>Copy link</button>
            </div>
            <p className="status" role="status">{shareStatus}</p>
          </div>
        </section>
      )}
    </main>
  );
}
