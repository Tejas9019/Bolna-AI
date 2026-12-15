import { useEffect, useRef, useState } from "react";

export type Csrf = { header: string; token: string; parameter: string };

const formats = [
  { mime: "audio/webm;codecs=opus", extension: "webm" },
  { mime: "audio/mp4", extension: "mp4" },
  { mime: "audio/ogg;codecs=opus", extension: "ogg" },
  { mime: "audio/webm", extension: "webm" }
];

function supportedFormat() {
  if (typeof MediaRecorder === "undefined" || !navigator.mediaDevices?.getUserMedia) return;
  return formats.find(({ mime }) => MediaRecorder.isTypeSupported(mime));
}

export function isRecordingSupported(): boolean {
  return Boolean(supportedFormat());
}

type Recording = {
  recorder: MediaRecorder;
  stream: MediaStream;
  timer?: number;
  disposed: boolean;
};

function release(recording: Recording) {
  window.clearTimeout(recording.timer);
  recording.stream.getTracks().forEach(track => track.stop());
}

export function useVoiceRecorder(csrf: Csrf) {
  const active = useRef<Recording | undefined>(undefined);
  const upload = useRef<AbortController | undefined>(undefined);
  const playback = useRef<HTMLAudioElement>(null);
  const [url, setUrl] = useState("");
  const [recording, setRecording] = useState(false);
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState("");
  const mounted = useRef(true);

  useEffect(() => {
    function cleanup() {
      upload.current?.abort();
      if (active.current) {
        active.current.disposed = true;
        release(active.current);
        active.current = undefined;
        setRecording(false);
        setBusy(false);
        setStatus("");
      }
    }
    window.addEventListener("pagehide", cleanup);
    return () => {
      mounted.current = false;
      cleanup();
      window.removeEventListener("pagehide", cleanup);
    };
  }, []);

  useEffect(() => {
    if (!url) return;
    void playback.current?.play().catch(() => setStatus("Press play to hear the reply."));
    return () => URL.revokeObjectURL(url);
  }, [url]);

  async function send(clip: Blob, extension: string) {
    if (!clip.size || clip.size > 2_000_000) {
      setStatus("Try recording a shorter message.");
      setBusy(false);
      return;
    }
    setUrl("");
    setStatus("Sending your message...");
    const form = new FormData();
    form.append("audio", clip, "message." + extension);
    const controller = new AbortController();
    upload.current = controller;
    const timer = window.setTimeout(() => controller.abort(), 90_000);
    try {
      const response = await fetch("/call/voice", {
        method: "POST", headers: { [csrf.header]: csrf.token },
        body: form, signal: controller.signal
      });
      if (response.status === 401 || response.status === 403) {
        setStatus("Your session may have expired. Refresh to sign in again.");
        return;
      }
      if (response.status === 429) {
        setStatus("The voice agent is busy. Try again in a minute.");
        return;
      }
      if (!response.ok) throw new Error("Voice request failed");
      const wave = await response.blob();
      if (mounted.current) {
        setStatus("Reply ready.");
        setUrl(URL.createObjectURL(wave));
      }
    } catch {
      if (mounted.current) setStatus("The agent could not reply. Try again or use the phone dialer if available.");
    } finally {
      window.clearTimeout(timer);
      if (upload.current === controller) upload.current = undefined;
      if (mounted.current) setBusy(false);
    }
  }

  async function toggle() {
    if (active.current?.recorder.state === "recording") {
      active.current.recorder.stop();
      setBusy(true);
      return;
    }

    const format = supportedFormat();
    if (!format || !csrf.header || !csrf.token) return;
    setBusy(true);
    playback.current?.pause();
    setStatus("Waiting for microphone permission...");
    let stream: MediaStream | undefined;
    try {
      stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      if (!mounted.current) {
        stream.getTracks().forEach(track => track.stop());
        return;
      }
      const recorder = new MediaRecorder(stream, { mimeType: format.mime });
      const current: Recording = { recorder, stream, disposed: false };
      const chunks: Blob[] = [];
      recorder.addEventListener("dataavailable", ({ data }) => {
        if (data.size > 0) chunks.push(data);
      });
      recorder.addEventListener("error", () => {
        if (current.disposed) return;
        current.disposed = true;
        release(current);
        active.current = undefined;
        setRecording(false);
        setBusy(false);
        setStatus("Recording failed. Please try again.");
      });
      recorder.addEventListener("stop", () => {
        if (current.disposed) return;
        release(current);
        active.current = undefined;
        setRecording(false);
        setBusy(true);
        void send(new Blob(chunks, { type: recorder.mimeType || format.mime }), format.extension);
      });
      recorder.start();
      active.current = current;
      current.timer = window.setTimeout(() => {
        if (recorder.state === "recording") recorder.stop();
      }, 30_000);
      setRecording(true);
      setBusy(false);
      setStatus("Recording...");
    } catch (error) {
      stream?.getTracks().forEach(track => track.stop());
      if (mounted.current) {
        setStatus(error instanceof DOMException && error.name === "NotAllowedError"
          ? "Allow microphone access in your browser to record a message."
          : "Could not start recording. Check your microphone and try again.");
        setBusy(false);
      }
    }
  }

  return { recording, busy, status, url, playback, toggle };
}
