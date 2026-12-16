import { useEffect, useState, type FormEvent } from "react";
import type { Csrf } from "./useVoiceRecorder";

type Entry = { call_sid: string; speaker: string; utterance: string; created_at: string };
type Recording = { recording_sid: string; call_sid: string };
const endpoint = "/call/follow-up";

export function CallbackPanel({ csrf }: { csrf: Csrf }) {
  const [available, setAvailable] = useState(false);
  const [phone, setPhone] = useState("");
  const [code, setCode] = useState("");
  const [stage, setStage] = useState<"phone" | "code" | "done">("phone");
  const [status, setStatus] = useState("");
  const [sending, setSending] = useState(false);
  const [history, setHistory] = useState<Entry[]>();
  const [recordings, setRecordings] = useState<Recording[]>([]);

  useEffect(() => {
    const controller = new AbortController();
    fetch(endpoint, { signal: controller.signal }).then(response => {
      if (response.ok) setAvailable(true);
    }).catch(() => {});
    return () => controller.abort();
  }, []);

  async function submit(event: FormEvent) {
    event.preventDefault();
    setSending(true);
    setStatus("");
    try {
      const response = await fetch(stage === "phone" ? endpoint + "/code" : endpoint, {
        method: "POST",
        headers: { "Content-Type": "application/json", [csrf.header]: csrf.token },
        body: JSON.stringify(stage === "phone" ? { phone: phone.trim() } : { code: code.trim() })
      });
      if (response.status === 429) {
        setStatus("Wait a minute before requesting another code.");
      } else if (response.status === 400) {
        setStatus(stage === "code" ? "That code is invalid or expired." : "Enter a valid phone number.");
      } else if (!response.ok) {
        setStatus("The request could not be completed. Please try again.");
      } else if (stage === "phone") {
        setStage("code");
        setStatus("Verification code sent.");
      } else {
        const result = await response.json();
        setStage("done");
        setStatus(result.status === "already-scheduled"
          ? "You already have a callback scheduled."
          : "Your callback is scheduled.");
      }
    } catch {
      setStatus("The request could not be completed. Please try again.");
    } finally {
      setSending(false);
    }
  }

  async function showHistory() {
    try {
      const [response, audio] = await Promise.all([
        fetch(endpoint + "/history"), fetch(endpoint + "/recordings")
      ]);
      if (!response.ok || !audio.ok) throw new Error();
      setHistory(await response.json() as Entry[]);
      setRecordings(await audio.json() as Recording[]);
    } catch {
      setStatus("Your transcripts could not be loaded.");
    }
  }

  if (!available) return null;

  return (
    <section className="panel share" aria-labelledby="callback-heading">
      <div className="share-controls">
        <h2 id="callback-heading">Request a callback</h2>
        <p>We may call up to three times, 24 hours apart. Calls are recorded.
          If we miss you on the third try, we may leave a voicemail and send a text.</p>
        {stage !== "done" && (
          <form onSubmit={submit}>
            <div className="link-row">
              {stage === "phone" ? (
                <input type="tel" autoComplete="tel" aria-label="Phone number with country code"
                       placeholder="+12025550107" value={phone} required
                       onChange={event => setPhone(event.target.value)} />
              ) : (
                <input type="text" inputMode="numeric" autoComplete="one-time-code"
                       aria-label="Verification code" placeholder="Verification code" value={code}
                       required onChange={event => setCode(event.target.value)} />
              )}
              <button className="button primary" type="submit" disabled={sending}>
                {stage === "phone" ? "Send verification code" : "Verify and request callback"}
              </button>
              {stage === "code" && (
                <button className="button secondary" type="button" disabled={sending}
                        onClick={() => { setStage("phone"); setCode(""); setStatus(""); }}>Change number</button>
              )}
            </div>
          </form>
        )}
        <p className="status" role="status">{status}</p>
        <button type="button" className="button secondary" onClick={() => void showHistory()}>View transcripts</button>
        {history && (history.length > 0 ? (
          <ol>{history.map((entry, index) => (
            <li key={entry.call_sid + ":" + index}><strong>{entry.speaker}</strong> {entry.utterance}</li>
          ))}</ol>
        ) : <p>No callback transcripts yet.</p>)}
        {recordings.map(recording => (
          <audio key={recording.recording_sid} controls preload="none" aria-label="Callback recording"
                 src={endpoint + "/recordings/" + recording.recording_sid} />
        ))}
      </div>
    </section>
  );
}
