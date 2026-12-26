import type { TargetLanguage } from "../../server/realtime-token";
import {
  buildTurnTranslationPrompt,
  classifyInputTranscript,
  sanitizeTranslationCaption,
} from "./hebrewGate";
import {
  acquireMicrophoneStream,
  isBluetoothMicLabel,
  listAudioInputs,
  selectPreferredRoomMic,
  startMicLevelMonitor,
  type MicLevelHandle,
} from "./audioDevices";

export type SessionStatus =
  | "idle"
  | "connecting"
  | "listening"
  | "reconnecting"
  | "error";

export interface CaptionEntry {
  id: string;
  text: string;
  isFinal: boolean;
  timestamp: number;
}

export interface RealtimeTokenResponse {
  clientSecret: string;
  expiresAt: number | null;
  model: string;
  targetLanguage: TargetLanguage;
  voice: string;
  speed: number;
}

export interface RealtimeClientCallbacks {
  onStatusChange: (status: SessionStatus, message?: string) => void;
  onCaptionUpdate: (entry: CaptionEntry) => void;
  onSpeechActivity: (hearingSpeech: boolean) => void;
  onSpeakingChange: (isSpeaking: boolean) => void;
  onIgnoredSpeech: (script: "russian" | "english" | "other") => void;
  onMicLevel?: (level: number) => void;
  onActiveMicLabel?: (label: string) => void;
}

export interface RealtimeClientConfig {
  targetLanguage: TargetLanguage;
  speed: number;
  deviceId?: string | null;
  muted: boolean;
  audioElement: HTMLAudioElement;
  fetchImpl?: typeof fetch;
  createPeerConnection?: () => RTCPeerConnection;
  acquireMic?: (deviceId?: string | null) => Promise<MediaStream>;
  tokenEndpoint?: string;
  callsEndpoint?: string;
  rolloverMs?: number;
}

interface PendingHebrewTurn {
  itemId: string;
  isMixed: boolean;
}

const MAX_RETAINED_HEBREW_ITEMS = 2;
const DEFAULT_ROLLOVER_MS = 50 * 60 * 1000;

export function buildSessionUpdateEvent(targetLanguage: TargetLanguage, speed: number) {
  const languageName = targetLanguage === "ru" ? "Russian" : "English";
  return {
    type: "session.update",
    session: {
      type: "realtime",
      instructions: `You are a live simultaneous ear-piece interpreter translating ONLY spoken Hebrew into natural spoken ${languageName}. Translate ONLY Hebrew words briskly and concisely. Ignore English and Russian completely. Never add commentary or Hebrew characters.`,
      audio: {
        output: {
          speed,
        },
      },
    },
  };
}

export function classifyMicrophoneError(err: unknown): string {
  const name = err instanceof Error ? err.name : "";
  const message = err instanceof Error ? err.message : String(err || "");

  if (name === "NotAllowedError" || name === "PermissionDeniedError") {
    return "Microphone access is blocked. Allow microphone in Chrome site settings, then tap Try Again.";
  }
  if (name === "NotFoundError" || name === "DevicesNotFoundError") {
    return "No microphone was found on this device. Connect a mic or check Android permissions, then tap Try Again.";
  }
  if (name === "NotReadableError" || name === "TrackStartError") {
    return "Another app is currently using the microphone. Close it and tap Try Again.";
  }
  if (message.trim()) {
    return message;
  }
  return "Could not access the microphone. Check permissions and tap Try Again.";
}

export class IvritEarRealtimeClient {
  private readonly callbacks: RealtimeClientCallbacks;
  private readonly fetchImpl: typeof fetch;
  private readonly createPeerConnection: () => RTCPeerConnection;
  private readonly acquireMic: (deviceId?: string | null) => Promise<MediaStream>;
  private readonly tokenEndpoint: string;
  private readonly callsEndpoint: string;
  private readonly audioElement: HTMLAudioElement;
  private readonly rolloverMs: number;

  private targetLanguage: TargetLanguage;
  private speed: number;
  private deviceId: string | null;
  private muted: boolean;

  private pc: RTCPeerConnection | null = null;
  private dc: RTCDataChannel | null = null;
  private micStream: MediaStream | null = null;
  private levelHandle: MicLevelHandle | null = null;
  private rolloverTimer: number | null = null;

  private isStopping = false;
  private responseActive = false;
  private pendingTurns: PendingHebrewTurn[] = [];
  private retainedHebrewItemIds: string[] = [];
  private activeResponseBuffers = new Map<string, string>();
  private reconnectAttempts = 0;

  constructor(config: RealtimeClientConfig, callbacks: RealtimeClientCallbacks) {
    this.callbacks = callbacks;
    this.targetLanguage = config.targetLanguage;
    this.speed = config.speed;
    this.deviceId = config.deviceId ?? null;
    this.muted = config.muted;
    this.audioElement = config.audioElement;
    this.fetchImpl = config.fetchImpl ?? ((...args) => fetch(...args));
    this.createPeerConnection = config.createPeerConnection ?? (() => new RTCPeerConnection());
    this.acquireMic = config.acquireMic ?? acquireMicrophoneStream;
    this.tokenEndpoint = config.tokenEndpoint ?? "/api/realtime-token";
    this.callsEndpoint = config.callsEndpoint ?? "https://api.openai.com/v1/realtime/calls";
    this.rolloverMs = config.rolloverMs ?? DEFAULT_ROLLOVER_MS;
  }

  public async start(): Promise<void> {
    this.isStopping = false;
    this.reconnectAttempts = 0;
    await this.connect("connecting");
  }

  public setMuted(muted: boolean): void {
    this.muted = muted;
    this.audioElement.muted = muted;
  }

  public updatePreferences(next: { targetLanguage?: TargetLanguage; speed?: number }): void {
    let changed = false;
    if (next.targetLanguage && next.targetLanguage !== this.targetLanguage) {
      this.targetLanguage = next.targetLanguage;
      changed = true;
    }
    if (typeof next.speed === "number" && next.speed !== this.speed) {
      this.speed = next.speed;
      changed = true;
    }
    if (changed && this.dc && this.dc.readyState === "open") {
      this.sendEvent(buildSessionUpdateEvent(this.targetLanguage, this.speed));
    }
  }

  public stop(): void {
    this.isStopping = true;
    this.cleanupConnection(true);
    this.callbacks.onSpeechActivity(false);
    this.callbacks.onSpeakingChange(false);
    this.callbacks.onStatusChange("idle");
  }

  /**
   * Exposed for deterministic unit & E2E testing of incoming OpenAI Realtime DataChannel events.
   */
  public handleServerEvent(raw: unknown): void {
    if (!raw || typeof raw !== "object") return;
    const evt = raw as Record<string, unknown>;
    const type = typeof evt.type === "string" ? evt.type : "";

    switch (type) {
      case "input_audio_buffer.speech_started": {
        this.callbacks.onSpeechActivity(true);
        break;
      }

      case "input_audio_buffer.speech_stopped": {
        this.callbacks.onSpeechActivity(false);
        break;
      }

      case "conversation.item.input_audio_transcription.completed": {
        const itemId = typeof evt.item_id === "string" ? evt.item_id : "";
        const transcript = typeof evt.transcript === "string" ? evt.transcript : "";
        const classification = classifyInputTranscript(transcript);

        if (!classification.shouldTranslate) {
          if (itemId) {
            this.sendEvent({ type: "conversation.item.delete", item_id: itemId });
          }
          if (
            classification.detectedScript === "russian" ||
            classification.detectedScript === "english" ||
            classification.detectedScript === "other"
          ) {
            this.callbacks.onIgnoredSpeech(classification.detectedScript);
          }
          return;
        }

        if (itemId) {
          this.retainedHebrewItemIds.push(itemId);
        }

        this.pendingTurns.push({
          itemId,
          isMixed: classification.detectedScript === "mixed-hebrew",
        });
        this.flushNextHebrewTurn();
        break;
      }

      case "response.created": {
        this.responseActive = true;
        this.callbacks.onSpeakingChange(true);
        break;
      }

      case "response.output_audio_transcript.delta": {
        const responseId =
          typeof evt.response_id === "string" ? evt.response_id : "current";
        const delta = typeof evt.delta === "string" ? evt.delta : "";
        const prev = this.activeResponseBuffers.get(responseId) || "";
        const next = prev + delta;
        this.activeResponseBuffers.set(responseId, next);
        const clean = sanitizeTranslationCaption(next);
        if (clean) {
          this.callbacks.onCaptionUpdate({
            id: responseId,
            text: clean,
            isFinal: false,
            timestamp: Date.now(),
          });
        }
        break;
      }

      case "response.output_audio_transcript.done": {
        const responseId =
          typeof evt.response_id === "string" ? evt.response_id : "current";
        const transcript =
          typeof evt.transcript === "string"
            ? evt.transcript
            : this.activeResponseBuffers.get(responseId) || "";
        const clean = sanitizeTranslationCaption(transcript);
        this.activeResponseBuffers.delete(responseId);
        if (clean) {
          this.callbacks.onCaptionUpdate({
            id: responseId,
            text: clean,
            isFinal: true,
            timestamp: Date.now(),
          });
        }
        break;
      }

      case "response.done": {
        this.responseActive = false;
        this.callbacks.onSpeakingChange(false);
        this.pruneRetainedContext();
        this.flushNextHebrewTurn();
        break;
      }

      case "error": {
        const errObj = evt.error as { message?: string; code?: string } | undefined;
        const code = errObj?.code || "";
        const message = errObj?.message || "Live translation encountered a temporary issue.";
        // Ignore benign item deletion races or duplicate response timing edge cases
        if (
          code === "item_delete_not_found" ||
          code === "conversation_already_has_active_response"
        ) {
          return;
        }
        this.responseActive = false;
        this.callbacks.onSpeakingChange(false);
        this.callbacks.onStatusChange("error", message);
        break;
      }

      default:
        break;
    }
  }

  private flushNextHebrewTurn(): void {
    if (this.responseActive) return;
    const next = this.pendingTurns.shift();
    if (!next) return;

    this.responseActive = true;
    this.sendEvent({
      type: "response.create",
      response: {
        output_modalities: ["audio"],
        instructions: buildTurnTranslationPrompt(this.targetLanguage, next.isMixed),
      },
    });
  }

  private pruneRetainedContext(): void {
    while (this.retainedHebrewItemIds.length > MAX_RETAINED_HEBREW_ITEMS) {
      const oldestId = this.retainedHebrewItemIds.shift();
      if (oldestId) {
        this.sendEvent({ type: "conversation.item.delete", item_id: oldestId });
      }
    }
  }

  private sendEvent(payload: Record<string, unknown>): void {
    if (!this.dc || this.dc.readyState !== "open") return;
    try {
      this.dc.send(JSON.stringify(payload));
    } catch {
      // Ignore send errors while tearing down
    }
  }

  private async connect(phase: "connecting" | "reconnecting"): Promise<void> {
    this.callbacks.onStatusChange(
      phase,
      phase === "reconnecting"
        ? "Live connection paused due to weak signal. Reconnecting automatically..."
        : "Connecting live audio...",
    );

    try {
      if (!this.micStream) {
        let targetDeviceId = this.deviceId;
        if (!targetDeviceId || targetDeviceId === "auto") {
          const initialStream = await this.acquireMic(null);
          const inputs = await listAudioInputs();
          const preferred = selectPreferredRoomMic(inputs);
          const currentTrack = initialStream.getAudioTracks()[0];
          const currentDeviceId = currentTrack?.getSettings?.().deviceId;
          if (preferred && preferred.deviceId && preferred.deviceId !== currentDeviceId) {
            initialStream.getTracks().forEach((t) => t.stop());
            this.micStream = await this.acquireMic(preferred.deviceId);
          } else {
            this.micStream = initialStream;
          }
        } else {
          this.micStream = await this.acquireMic(targetDeviceId);
        }

        const activeTrack = this.micStream.getAudioTracks()[0];
        const micLabel = activeTrack?.label?.trim() || "Phone Microphone";
        this.callbacks.onActiveMicLabel?.(micLabel);

        if (this.callbacks.onMicLevel) {
          this.levelHandle?.stop();
          this.levelHandle = startMicLevelMonitor(this.micStream, this.callbacks.onMicLevel);
        }
      }
    } catch (err) {
      this.cleanupConnection(true);
      this.callbacks.onStatusChange("error", classifyMicrophoneError(err));
      return;
    }

    if (this.isStopping) return;

    const activeMicLabel = this.micStream.getAudioTracks()[0]?.label || "";
    const nearField = isBluetoothMicLabel(activeMicLabel);

    let tokenData: RealtimeTokenResponse;
    try {
      const tokenRes = await this.fetchImpl(this.tokenEndpoint, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          targetLanguage: this.targetLanguage,
          speed: this.speed,
          nearField,
        }),
      });
      if (!tokenRes.ok) {
        let errMessage = "Could not start live translation session. Please try again.";
        try {
          const errJson = (await tokenRes.json()) as { error?: string };
          if (errJson?.error) errMessage = errJson.error;
        } catch {
          // Use default message
        }
        throw new Error(errMessage);
      }
      tokenData = (await tokenRes.json()) as RealtimeTokenResponse;
      if (!tokenData.clientSecret) {
        throw new Error("Live session token was empty. Please try again.");
      }
    } catch (err) {
      this.cleanupConnection(false);
      const msg =
        err instanceof Error && err.message
          ? err.message
          : "Could not reach translation server. Check your internet connection and tap Try Again.";
      this.callbacks.onStatusChange("error", msg);
      return;
    }

    if (this.isStopping) return;

    try {
      this.cleanupConnection(false);
      const pc = this.createPeerConnection();
      this.pc = pc;

      this.audioElement.autoplay = true;
      this.audioElement.muted = this.muted;
      pc.ontrack = (event) => {
        const remoteStream = event.streams?.[0];
        if (remoteStream) {
          this.audioElement.srcObject = remoteStream;
          void this.audioElement.play?.().catch(() => {});
        }
      };

      const audioTrack = this.micStream.getAudioTracks()[0];
      if (audioTrack) {
        pc.addTrack(audioTrack, this.micStream);
      }

      const dc = pc.createDataChannel("oai-events");
      this.dc = dc;
      dc.onopen = () => {
        if (this.isStopping) return;
        this.reconnectAttempts = 0;
        this.callbacks.onStatusChange("listening");
        this.scheduleRollover();
      };
      dc.onmessage = (event) => {
        try {
          const parsed = JSON.parse(String(event.data));
          this.handleServerEvent(parsed);
        } catch {
          // Ignore non-JSON frames
        }
      };
      dc.onclose = () => {
        if (!this.isStopping) {
          void this.handleUnexpectedDisconnect();
        }
      };

      pc.onconnectionstatechange = () => {
        if (this.isStopping) return;
        const state = pc.connectionState;
        if (state === "failed" || state === "disconnected") {
          void this.handleUnexpectedDisconnect();
        }
      };

      const offer = await pc.createOffer();
      await pc.setLocalDescription(offer);

      const sdpRes = await this.fetchImpl(this.callsEndpoint, {
        method: "POST",
        headers: {
          Authorization: `Bearer ${tokenData.clientSecret}`,
          "Content-Type": "application/sdp",
        },
        body: offer.sdp,
      });

      if (!sdpRes.ok) {
        const detail = await sdpRes.text().catch(() => "");
        throw new Error(
          detail
            ? `OpenAI live audio handshake failed (HTTP ${sdpRes.status}).`
            : `Could not connect live voice stream (HTTP ${sdpRes.status}).`,
        );
      }

      const answerSdp = await sdpRes.text();
      await pc.setRemoteDescription({ type: "answer", sdp: answerSdp });
    } catch (err) {
      this.cleanupConnection(false);
      const msg =
        err instanceof Error && err.message
          ? err.message
          : "Live audio connection failed. Check your signal and tap Try Again.";
      this.callbacks.onStatusChange("error", msg);
    }
  }

  private scheduleRollover(): void {
    if (this.rolloverTimer !== null) {
      window.clearTimeout(this.rolloverTimer);
    }
    this.rolloverTimer = window.setTimeout(() => {
      if (!this.isStopping) {
        void this.connect("reconnecting");
      }
    }, this.rolloverMs);
  }

  private async handleUnexpectedDisconnect(): Promise<void> {
    if (this.isStopping) return;
    if (this.reconnectAttempts >= 2) {
      this.cleanupConnection(true);
      this.callbacks.onStatusChange(
        "error",
        "Live connection dropped due to weak signal. Tap Try Again to resume.",
      );
      return;
    }

    this.reconnectAttempts += 1;
    this.cleanupConnection(false);
    await new Promise((resolve) => window.setTimeout(resolve, 750 * this.reconnectAttempts));
    if (!this.isStopping) {
      await this.connect("reconnecting");
    }
  }

  private cleanupConnection(releaseMic: boolean): void {
    if (this.rolloverTimer !== null) {
      window.clearTimeout(this.rolloverTimer);
      this.rolloverTimer = null;
    }
    this.responseActive = false;
    this.pendingTurns = [];
    this.retainedHebrewItemIds = [];
    this.activeResponseBuffers.clear();

    if (this.dc) {
      this.dc.onopen = null;
      this.dc.onmessage = null;
      this.dc.onclose = null;
      try {
        this.dc.close();
      } catch {
        // Ignore close errors
      }
      this.dc = null;
    }

    if (this.pc) {
      this.pc.ontrack = null;
      this.pc.onconnectionstatechange = null;
      try {
        this.pc.close();
      } catch {
        // Ignore close errors
      }
      this.pc = null;
    }

    this.audioElement.srcObject = null;

    if (releaseMic) {
      this.levelHandle?.stop();
      this.levelHandle = null;
      if (this.micStream) {
        this.micStream.getTracks().forEach((track) => track.stop());
        this.micStream = null;
      }
      this.callbacks.onMicLevel?.(0);
    }
  }
}
