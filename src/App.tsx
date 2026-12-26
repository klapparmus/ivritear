import { useEffect, useMemo, useRef, useState } from "react";
import {
  AlertCircle,
  Bluetooth,
  Download,
  Headphones,
  Info,
  Mic,
  Pause,
  Play,
  Trash2,
  Volume2,
  VolumeX,
} from "lucide-react";
import type { TargetLanguage } from "../server/realtime-token";
import { listAudioInputs, type AudioInputOption } from "./lib/audioDevices";
import { playHeadsetVoiceCheck } from "./lib/headsetTest";
import {
  IvritEarRealtimeClient,
  type CaptionEntry,
  type RealtimeClientCallbacks,
  type RealtimeClientConfig,
  type SessionStatus,
} from "./lib/realtimeClient";
import { ScreenWakeLockController } from "./lib/wakeLock";

const MAX_CAPTIONS = 30;
const WAVE_BAR_WEIGHTS = [0.32, 0.55, 0.85, 1, 0.72, 0.92, 0.62, 0.44, 0.78, 0.48, 0.3];

interface BeforeInstallPromptEvent extends Event {
  prompt: () => Promise<void>;
  userChoice: Promise<{ outcome: "accepted" | "dismissed" }>;
}

export interface AppProps {
  clientFactory?: (
    config: RealtimeClientConfig,
    callbacks: RealtimeClientCallbacks,
  ) => IvritEarRealtimeClient;
}

export default function App({ clientFactory }: AppProps) {
  const [status, setStatus] = useState<SessionStatus>("idle");
  const [statusMessage, setStatusMessage] = useState<string>("");
  const [targetLanguage, setTargetLanguage] = useState<TargetLanguage>("en");
  const [speed, setSpeed] = useState<number>(1.25);
  const [keepAwake, setKeepAwake] = useState<boolean>(true);
  const [voiceMuted, setVoiceMuted] = useState<boolean>(false);
  const [captions, setCaptions] = useState<CaptionEntry[]>([]);
  const [hearingSpeech, setHearingSpeech] = useState<boolean>(false);
  const [isSpeaking, setIsSpeaking] = useState<boolean>(false);
  const [ignoredCount, setIgnoredCount] = useState<number>(0);
  const [micLevel, setMicLevel] = useState<number>(0);
  const [audioInputs, setAudioInputs] = useState<AudioInputOption[]>([]);
  const [selectedDeviceId, setSelectedDeviceId] = useState<string>("auto");
  const [activeMicLabel, setActiveMicLabel] = useState<string>("Phone Mic");
  const [headsetTestStatus, setHeadsetTestStatus] = useState<string>("");
  const [showInfo, setShowInfo] = useState<boolean>(false);
  const [installPrompt, setInstallPrompt] = useState<BeforeInstallPromptEvent | null>(null);

  const audioRef = useRef<HTMLAudioElement | null>(null);
  const clientRef = useRef<IvritEarRealtimeClient | null>(null);
  const wakeLockRef = useRef<ScreenWakeLockController>(new ScreenWakeLockController());
  const feedEndRef = useRef<HTMLDivElement | null>(null);

  const isLiveScreen = status !== "idle";

  useEffect(() => {
    void listAudioInputs()
      .then((inputs) => setAudioInputs(inputs))
      .catch(() => {});

    const handleInstallPrompt = (event: Event) => {
      event.preventDefault();
      setInstallPrompt(event as BeforeInstallPromptEvent);
    };
    window.addEventListener("beforeinstallprompt", handleInstallPrompt);

    const handleOffline = () => {
      if (clientRef.current) {
        setStatus("error");
        setStatusMessage(
          "You are offline. Reconnect to Wi-Fi or mobile data, then tap Try Again.",
        );
      }
    };
    window.addEventListener("offline", handleOffline);

    return () => {
      window.removeEventListener("beforeinstallprompt", handleInstallPrompt);
      window.removeEventListener("offline", handleOffline);
      clientRef.current?.stop();
      void wakeLockRef.current.release();
    };
  }, []);

  useEffect(() => {
    feedEndRef.current?.scrollIntoView?.({ behavior: "smooth", block: "end" });
  }, [captions]);

  useEffect(() => {
    if (keepAwake && (status === "connecting" || status === "listening" || status === "reconnecting")) {
      void wakeLockRef.current.acquire();
    } else {
      void wakeLockRef.current.release();
    }
  }, [keepAwake, status]);

  const handleLanguageChange = (nextLang: TargetLanguage) => {
    setTargetLanguage(nextLang);
    clientRef.current?.updatePreferences({ targetLanguage: nextLang });
  };

  const handleSpeedChange = (nextSpeed: number) => {
    setSpeed(nextSpeed);
    clientRef.current?.updatePreferences({ speed: nextSpeed });
  };

  const handleToggleMute = () => {
    setVoiceMuted((prev) => {
      const next = !prev;
      clientRef.current?.setMuted(next);
      return next;
    });
  };

  const handleClearCaptions = () => {
    setCaptions([]);
    setIgnoredCount(0);
  };

  const handleTestHeadset = async () => {
    setHeadsetTestStatus("Playing sample in headset...");
    await playHeadsetVoiceCheck(targetLanguage);
    window.setTimeout(() => setHeadsetTestStatus(""), 2200);
  };

  const handleInstallApp = async () => {
    if (!installPrompt) return;
    await installPrompt.prompt();
    const choice = await installPrompt.userChoice;
    if (choice.outcome === "accepted") {
      setInstallPrompt(null);
    }
  };

  const handleStartListening = async () => {
    if (typeof navigator !== "undefined" && navigator.onLine === false) {
      setStatus("error");
      setStatusMessage("You are offline. Reconnect to Wi-Fi or mobile data, then tap Try Again.");
      return;
    }

    const audioEl = audioRef.current;
    if (!audioEl) return;

    clientRef.current?.stop();
    setStatusMessage("");

    const config: RealtimeClientConfig = {
      targetLanguage,
      speed,
      deviceId: selectedDeviceId,
      muted: voiceMuted,
      audioElement: audioEl,
    };

    const callbacks: RealtimeClientCallbacks = {
      onStatusChange: (nextStatus, message) => {
        setStatus(nextStatus);
        setStatusMessage(message || "");
        if (nextStatus === "listening") {
          void listAudioInputs()
            .then((inputs) => setAudioInputs(inputs))
            .catch(() => {});
        }
      },
      onCaptionUpdate: (entry) => {
        setCaptions((prev) => {
          const existingIdx = prev.findIndex((item) => item.id === entry.id);
          if (existingIdx >= 0) {
            const copy = prev.slice();
            copy[existingIdx] = entry;
            return copy;
          }
          const next = [...prev, entry];
          return next.length > MAX_CAPTIONS ? next.slice(next.length - MAX_CAPTIONS) : next;
        });
      },
      onSpeechActivity: (active) => setHearingSpeech(active),
      onSpeakingChange: (speaking) => setIsSpeaking(speaking),
      onIgnoredSpeech: () => setIgnoredCount((c) => c + 1),
      onMicLevel: (level) => setMicLevel(level),
      onActiveMicLabel: (label) => setActiveMicLabel(label),
    };

    const client = clientFactory
      ? clientFactory(config, callbacks)
      : new IvritEarRealtimeClient(config, callbacks);

    clientRef.current = client;
    await client.start();
  };

  const handlePauseListening = () => {
    clientRef.current?.stop();
    clientRef.current = null;
    setStatus("idle");
    setStatusMessage("");
    setHearingSpeech(false);
    setIsSpeaking(false);
    setMicLevel(0);
  };

  const statusLabel = useMemo(() => {
    if (status === "connecting") return "Connecting live audio...";
    if (status === "reconnecting") return "Reconnecting...";
    if (status === "error") return "Connection paused";
    if (isSpeaking) return "Translating Hebrew · In Sync";
    return "Listening · Hebrew Only";
  }, [status, isSpeaking]);

  return (
    <div className="app-shell">
      {/* Hidden audio element dedicated to OpenAI Realtime WebRTC Bluetooth headset playback */}
      <audio ref={audioRef} autoPlay playsInline aria-hidden="true" data-testid="headset-audio" />

      {!isLiveScreen ? (
        <>
          <header className="top-bar">
            <div className="brand-group">
              <h1 className="brand-title">IvritEar</h1>
              <p className="brand-subtitle">Live Hebrew-Only Translator</p>
            </div>
            <div className="header-actions">
              {installPrompt && (
                <button
                  type="button"
                  className="outline-btn"
                  onClick={() => void handleInstallApp()}
                >
                  <Download size={16} aria-hidden="true" />
                  Install
                </button>
              )}
              <button
                type="button"
                className="icon-btn"
                aria-label="Bluetooth & Privacy Info"
                onClick={() => setShowInfo(true)}
              >
                <Info size={20} aria-hidden="true" />
              </button>
            </div>
          </header>

          <main className="ready-body">
            <section className="hero-card" aria-label="Ready status">
              <div className="hero-emblem" aria-hidden="true">
                <Headphones size={38} strokeWidth={2} />
              </div>
              <h2 className="hero-title">Ready for Hebrew</h2>
              <p className="hero-desc">
                Speaks translations in sync into your Bluetooth headset and ignores English and
                Russian.
              </p>
            </section>

            <section className="controls-stack" aria-label="Session settings">
              <div className="control-card">
                <span className="control-label">Output Language</span>
                <div className="lang-toggle" role="group" aria-label="Output translation language">
                  <button
                    type="button"
                    className={`lang-btn ${targetLanguage === "en" ? "active" : ""}`}
                    aria-pressed={targetLanguage === "en"}
                    onClick={() => handleLanguageChange("en")}
                  >
                    English
                  </button>
                  <button
                    type="button"
                    className={`lang-btn ${targetLanguage === "ru" ? "active" : ""}`}
                    aria-pressed={targetLanguage === "ru"}
                    onClick={() => handleLanguageChange("ru")}
                  >
                    Russian
                  </button>
                </div>
              </div>

              <div className="control-card">
                <span className="control-label">Ear Pace</span>
                <div className="speed-pills" role="group" aria-label="Voice playback pace">
                  {[
                    { value: 1.0, label: "1.0x" },
                    { value: 1.25, label: "Instant" },
                    { value: 1.35, label: "Turbo" },
                  ].map((opt) => (
                    <button
                      key={opt.value}
                      type="button"
                      className={`speed-pill ${speed === opt.value ? "active" : ""}`}
                      aria-pressed={speed === opt.value}
                      onClick={() => handleSpeedChange(opt.value)}
                    >
                      {opt.label}
                    </button>
                  ))}
                </div>
              </div>

              <div className="control-card">
                <div>
                  <div className="control-label">Headset Check</div>
                  {headsetTestStatus && (
                    <div style={{ fontSize: "0.78rem", color: "#93c5fd", marginTop: 2 }}>
                      {headsetTestStatus}
                    </div>
                  )}
                </div>
                <button
                  type="button"
                  className="outline-btn"
                  onClick={() => void handleTestHeadset()}
                >
                  <Play size={16} aria-hidden="true" />
                  Test Headset Voice
                </button>
              </div>

              <div className="control-card">
                <label className="control-label" htmlFor="mic-source-select">
                  Room Microphone
                </label>
                <select
                  id="mic-source-select"
                  className="mic-select"
                  value={selectedDeviceId}
                  onChange={(e) => setSelectedDeviceId(e.target.value)}
                >
                  <option value="auto">Auto (Phone Mic Preferred)</option>
                  {audioInputs.map((input) => (
                    <option key={input.deviceId} value={input.deviceId}>
                      {input.label}
                      {input.isBluetooth ? " (Headset)" : ""}
                    </option>
                  ))}
                </select>
              </div>

              <div className="control-card">
                <span className="control-label" id="wake-lock-label">
                  Screen Awake: {keepAwake ? "On" : "Off"}
                </span>
                <button
                  type="button"
                  role="switch"
                  aria-checked={keepAwake}
                  aria-labelledby="wake-lock-label"
                  className="switch-btn"
                  onClick={() => setKeepAwake((v) => !v)}
                >
                  <span className="switch-knob" />
                </button>
              </div>
            </section>
          </main>

          <footer className="bottom-dock">
            <button
              type="button"
              className="primary-cta"
              onClick={() => void handleStartListening()}
            >
              <Mic size={20} aria-hidden="true" />
              Start Listening
            </button>
            <p className="privacy-note">Audio is streamed live and never saved.</p>
          </footer>
        </>
      ) : (
        <>
          <header className="live-top-bar">
            <div className="status-pill-group">
              <span className="status-indicator" role="status" aria-live="polite">
                <span className={`status-dot ${status}`} aria-hidden="true" />
                {statusLabel}
              </span>
              <span className="bt-badge" title={`Mic: ${activeMicLabel}`}>
                <Bluetooth size={13} aria-hidden="true" />
                {voiceMuted ? "Voice Muted" : "Bluetooth Audio"}
              </span>
            </div>

            <div className="lang-toggle" role="group" aria-label="Switch output language">
              <button
                type="button"
                className={`lang-btn ${targetLanguage === "en" ? "active" : ""}`}
                aria-pressed={targetLanguage === "en"}
                onClick={() => handleLanguageChange("en")}
              >
                EN
              </button>
              <button
                type="button"
                className={`lang-btn ${targetLanguage === "ru" ? "active" : ""}`}
                aria-pressed={targetLanguage === "ru"}
                onClick={() => handleLanguageChange("ru")}
              >
                RU
              </button>
            </div>
          </header>

          {status === "error" && (
            <div className="error-banner" role="alert">
              <div className="error-banner-row">
                <AlertCircle size={20} style={{ flexShrink: 0, marginTop: 1 }} aria-hidden="true" />
                <span>
                  {statusMessage ||
                    "Live connection paused. Check permissions or signal, then tap Try Again."}
                </span>
              </div>
              <button
                type="button"
                className="retry-btn"
                onClick={() => void handleStartListening()}
              >
                Try Again
              </button>
            </div>
          )}

          {status === "reconnecting" && statusMessage && (
            <div className="error-banner" role="status" style={{ borderColor: "var(--amber)", background: "rgba(251, 188, 4, 0.12)", color: "#fef3c7" }}>
              <div className="error-banner-row">
                <AlertCircle size={18} style={{ flexShrink: 0, marginTop: 1 }} aria-hidden="true" />
                <span>{statusMessage}</span>
              </div>
            </div>
          )}

          <main className="live-feed" aria-label="Live Hebrew translations" aria-live="polite">
            {captions.length === 0 ? (
              <div className="live-empty-hint">
                <div>
                  {status === "connecting"
                    ? "Connecting to live voice stream..."
                    : "Listening for Hebrew around you..."}
                </div>
                <div className="live-empty-sub">
                  Russian and English phrases stay completely silent.
                </div>
              </div>
            ) : (
              captions.map((item, idx) => {
                const distanceFromEnd = captions.length - 1 - idx;
                const tier =
                  distanceFromEnd === 0 ? "newest" : distanceFromEnd === 1 ? "recent" : "older";
                return (
                  <p key={item.id} className={`caption-line ${tier}`}>
                    {item.text}
                  </p>
                );
              })
            )}
            <div ref={feedEndRef} />
          </main>

          <div className="wave-strip" aria-hidden="true">
            {WAVE_BAR_WEIGHTS.map((weight, idx) => {
              const effectiveLevel =
                status === "listening"
                  ? Math.max(hearingSpeech || isSpeaking ? 0.28 : 0.12, micLevel)
                  : 0.08;
              const height = Math.round(6 + effectiveLevel * weight * 20);
              return (
                <span
                  key={idx}
                  className="wave-bar"
                  style={{
                    height: `${height}px`,
                    opacity: status === "listening" ? 0.45 + effectiveLevel * 0.55 : 0.25,
                  }}
                />
              );
            })}
          </div>

          <div className="live-meta-row">
            <span>Mic: {activeMicLabel}</span>
            <span>
              {ignoredCount > 0
                ? `${ignoredCount} EN/RU ${ignoredCount === 1 ? "phrase" : "phrases"} ignored`
                : "Hebrew-only filter active"}
            </span>
          </div>

          <footer className="bottom-dock">
            <div className="bottom-controls-row">
              <button
                type="button"
                className="primary-cta danger"
                onClick={handlePauseListening}
              >
                <Pause size={20} aria-hidden="true" />
                {status === "connecting" ? "Cancel" : "Pause Listening"}
              </button>

              <button
                type="button"
                className="icon-btn"
                aria-label={voiceMuted ? "Unmute headset voice" : "Mute headset voice"}
                aria-pressed={voiceMuted}
                onClick={handleToggleMute}
              >
                {voiceMuted ? (
                  <VolumeX size={22} aria-hidden="true" />
                ) : (
                  <Volume2 size={22} aria-hidden="true" />
                )}
              </button>

              <button
                type="button"
                className="icon-btn"
                aria-label="Clear screen"
                onClick={handleClearCaptions}
              >
                <Trash2 size={20} aria-hidden="true" />
              </button>
            </div>
          </footer>
        </>
      )}

      {showInfo && (
        <div
          className="modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-labelledby="info-modal-title"
          onClick={(e) => {
            if (e.target === e.currentTarget) setShowInfo(false);
          }}
        >
          <div className="modal-card">
            <h2 id="info-modal-title" className="modal-title">
              Bluetooth &amp; Privacy Tips
            </h2>
            <ul className="modal-list">
              <li>
                <strong>Keep your phone near the speaker:</strong> Auto mode prefers your phone&apos;s
                built-in microphone so it captures Hebrew speakers around you while keeping
                Bluetooth audio crisp in your ears.
              </li>
              <li>
                <strong>Strict Hebrew-only silence:</strong> Spoken English and Russian are filtered
                out before any translation voice is generated, so your headset stays quiet when you
                reply.
              </li>
              <li>
                <strong>Zero saved history:</strong> Audio streams live for real-time translation
                only. Closing or reloading the app clears every caption from memory.
              </li>
            </ul>
            <button
              type="button"
              className="primary-cta"
              style={{ width: "100%", minHeight: 48 }}
              onClick={() => setShowInfo(false)}
            >
              Got It
            </button>
          </div>
        </div>
      )}
    </div>
  );
}
