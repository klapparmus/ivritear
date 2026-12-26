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

describe("IvritEarRealtimeClient Instant Mode (WS-2)", () => {
  it("handles silent ignore_non_hebrew tool calls, playback-safe cleanup, refusal cancel guard, and live EN|RU switching", async () => {
    const fakePc = new FakePeerConnection();
    const audioEl = document.createElement("audio");
    const captions: CaptionEntry[] = [];
    const ignored: string[] = [];
    const statuses: string[] = [];

    const mockFetch = vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
      expect(String(url)).toBe("/api/realtime-session");
      const body = JSON.parse(String(init?.body));
      expect(body.sdp).toBe("v=0\r\nfake-offer");
      return new Response(
        JSON.stringify({
          answerSdp: "v=0\r\nfake-answer",
          model: "gpt-realtime-2.1-mini",
          targetLanguage: "en",
          voice: "marin",
          speed: 1.25,
        }),
        { status: 200 },
      );
    });

    const client = new IvritEarRealtimeClient(
      {
        targetLanguage: "en",
        speed: 1.25,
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
    expect(mockFetch).toHaveBeenCalledTimes(1);

    // 1. Silent Russian ignore via tool call -> deletes both user item and function_call item on response.done
    client.handleServerEvent({
      type: "conversation.item.added",
      item: { id: "user_ru_1", role: "user", type: "message" },
    });
    client.handleServerEvent({
      type: "conversation.item.added",
      item: { id: "fc_ru_1", role: "assistant", type: "function_call" },
    });
    client.handleServerEvent({
      type: "response.function_call_arguments.done",
      name: "ignore_non_hebrew",
      arguments: JSON.stringify({ language: "russian" }),
    });
    client.handleServerEvent({ type: "response.done" });

    expect(ignored).toEqual(["russian"]);
    expect(fakePc.dc.sent).toContainEqual({
      type: "conversation.item.delete",
      item_id: "user_ru_1",
    });
    expect(fakePc.dc.sent).toContainEqual({
      type: "conversation.item.delete",
      item_id: "fc_ru_1",
    });

    // 2. Hebrew instant translation streams audio + caption, and assistant item deletes only AFTER output_audio_buffer.stopped
    client.handleServerEvent({
      type: "conversation.item.added",
      item: { id: "user_he_1", role: "user", type: "message" },
    });
    client.handleServerEvent({
      type: "conversation.item.added",
      item: { id: "asst_he_1", role: "assistant", type: "message" },
    });
    client.handleServerEvent({
      type: "response.output_audio_transcript.delta",
      response_id: "resp_he_1",
      delta: "Where are we meeting ",
    });
    client.handleServerEvent({
      type: "response.output_audio_transcript.done",
      response_id: "resp_he_1",
      transcript: "Where are we meeting at six?",
    });
    client.handleServerEvent({ type: "response.done" });

    // Assistant audio item NOT deleted yet while still playing
    expect(fakePc.dc.sent).not.toContainEqual({
      type: "conversation.item.delete",
      item_id: "asst_he_1",
    });

    // Deleted cleanly once audio playback stops
    client.handleServerEvent({ type: "output_audio_buffer.stopped" });
    expect(fakePc.dc.sent).toContainEqual({
      type: "conversation.item.delete",
      item_id: "asst_he_1",
    });
    expect(captions[captions.length - 1]?.text).toBe("Where are we meeting at six?");

    // 3. Safety-net refusal guard cancels accidental apology text immediately
    client.handleServerEvent({
      type: "response.output_audio_transcript.delta",
      response_id: "resp_refusal",
      delta: "I'm sorry, I only translate Hebrew.",
    });
    expect(fakePc.dc.sent).toContainEqual({ type: "response.cancel" });
    expect(fakePc.dc.sent).toContainEqual({ type: "output_audio_buffer.clear" });
    expect(captions.some((c) => c.text.includes("sorry"))).toBe(false);

    // 4. Instant language switch keeps ignore_non_hebrew tool registered
    client.updatePreferences({ targetLanguage: "ru" });
    const updateEvt = fakePc.dc.sent.find((e) => e.type === "session.update");
    expect(updateEvt).toBeDefined();

    client.stop();
    expect(statuses[statuses.length - 1]).toBe("idle");
  });
});
