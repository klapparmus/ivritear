import { describe, expect, it, vi } from "vitest";
import { IvritEarRealtimeClient, type CaptionEntry } from "../src/lib/realtimeClient";

class FakeDataChannel {
  public readyState: RTCDataChannelState = "open";
  public onopen: (() => void) | null = null;
  public onmessage: ((ev: { data: string }) => void) | null = null;
  public onclose: (() => void) | null = null;
  public sent: Array<Record<string, unknown>> = [];

  send(raw: string) {
    this.sent.push(JSON.parse(raw));
  }

  close() {
    this.readyState = "closed";
  }
}

class FakePeerConnection {
  public ontrack: ((ev: { streams: MediaStream[] }) => void) | null = null;
  public onconnectionstatechange: (() => void) | null = null;
  public connectionState: RTCPeerConnectionState = "connected";
  public dc = new FakeDataChannel();

  addTrack() {
    return {} as RTCRtpSender;
  }

  createDataChannel() {
    return this.dc as unknown as RTCDataChannel;
  }

  async createOffer() {
    return { type: "offer", sdp: "v=0\r\nfake-offer" } as RTCSessionDescriptionInit;
  }

  async setLocalDescription() {}

  async setRemoteDescription() {
    queueMicrotask(() => {
      this.dc.onopen?.();
    });
  }

  close() {
    this.connectionState = "closed";
  }
}

function makeFakeStream(): MediaStream {
  const track = {
    label: "Built-in Microphone",
    stop: vi.fn(),
    getSettings: () => ({ deviceId: "phone-mic" }),
  };
  return {
    getAudioTracks: () => [track],
    getTracks: () => [track],
  } as unknown as MediaStream;
}

describe("IvritEarRealtimeClient WebRTC & Hebrew Gate Integration (WS-2)", () => {
  it("ignores English and Russian turns with zero response.create calls, translates Hebrew, and streams translation-only captions", async () => {
    const fakePc = new FakePeerConnection();
    const audioEl = document.createElement("audio");
    const captions: CaptionEntry[] = [];
    const ignored: string[] = [];
    const statuses: string[] = [];

    const mockFetch = vi.fn(async (url: RequestInfo | URL) => {
      if (String(url).includes("/api/realtime-token")) {
        return new Response(
          JSON.stringify({
            clientSecret: "ek_mock_123",
            expiresAt: 1800000000,
            model: "gpt-realtime-2.1-mini",
            targetLanguage: "en",
            voice: "marin",
            speed: 1.15,
          }),
          { status: 200 },
        );
      }
      return new Response("v=0\r\nfake-answer", { status: 200 });
    });

    const client = new IvritEarRealtimeClient(
      {
        targetLanguage: "en",
        speed: 1.15,
        muted: false,
        audioElement: audioEl,
        fetchImpl: mockFetch as unknown as typeof fetch,
        createPeerConnection: () => fakePc as unknown as RTCPeerConnection,
        acquireMic: async () => makeFakeStream(),
      },
      {
        onStatusChange: (status) => statuses.push(status),
        onCaptionUpdate: (entry) => captions.push(entry),
        onSpeechActivity: () => {},
        onSpeakingChange: () => {},
        onIgnoredSpeech: (script) => ignored.push(script),
      },
    );

    await client.start();
    await new Promise((r) => setTimeout(r, 10));
    expect(statuses).toContain("listening");

    // 1. Russian turn -> MUST be deleted, NEVER call response.create
    client.handleServerEvent({
      type: "conversation.item.input_audio_transcription.completed",
      item_id: "item_ru_1",
      transcript: "Привет, подожди минуту",
    });

    // 2. English turn -> MUST be deleted, NEVER call response.create
    client.handleServerEvent({
      type: "conversation.item.input_audio_transcription.completed",
      item_id: "item_en_1",
      transcript: "I will be right there in five minutes",
    });

    expect(ignored).toEqual(["russian", "english"]);
    expect(fakePc.dc.sent.filter((e) => e.type === "response.create")).toHaveLength(0);
    expect(fakePc.dc.sent.filter((e) => e.type === "conversation.item.delete")).toEqual([
      { type: "conversation.item.delete", item_id: "item_ru_1" },
      { type: "conversation.item.delete", item_id: "item_en_1" },
    ]);

    // 3. Hebrew turn -> triggers response.create immediately
    client.handleServerEvent({
      type: "conversation.item.input_audio_transcription.completed",
      item_id: "item_he_1",
      transcript: "איפה נפגשים בשש?",
    });

    const responseCreates = fakePc.dc.sent.filter((e) => e.type === "response.create");
    expect(responseCreates).toHaveLength(1);

    // 4. Back-to-back Hebrew turn while first is speaking -> queued until response.done
    client.handleServerEvent({
      type: "conversation.item.input_audio_transcription.completed",
      item_id: "item_he_2",
      transcript: "ליד הכניסה הראשית",
    });
    expect(fakePc.dc.sent.filter((e) => e.type === "response.create")).toHaveLength(1);

    // Stream translated caption delta & done (ensuring zero Hebrew text shown)
    client.handleServerEvent({
      type: "response.output_audio_transcript.delta",
      response_id: "resp_1",
      delta: "Where are we meeting ",
    });
    client.handleServerEvent({
      type: "response.output_audio_transcript.done",
      response_id: "resp_1",
      transcript: "Where are we meeting at six?",
    });
    client.handleServerEvent({ type: "response.done" });

    // Queued second Hebrew turn fires automatically right after first completes
    expect(fakePc.dc.sent.filter((e) => e.type === "response.create")).toHaveLength(2);
    expect(captions[captions.length - 1]?.text).toBe("Where are we meeting at six?");
    expect(captions[captions.length - 1]?.isFinal).toBe(true);

    // Instant language switch sends session.update without reconnecting
    client.updatePreferences({ targetLanguage: "ru" });
    expect(fakePc.dc.sent.some((e) => e.type === "session.update")).toBe(true);

    client.stop();
    expect(statuses[statuses.length - 1]).toBe("idle");
  });
});
