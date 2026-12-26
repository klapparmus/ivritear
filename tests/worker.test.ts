import { beforeEach, describe, expect, it, vi } from "vitest";
import worker from "../worker";
import {
  buildClientSecretPayload,
  buildInterpreterInstructions,
  clampVoiceSpeed,
  NATIVE_SCRIPT_TRANSCRIPTION_PROMPT,
  realtimeSessionRoute,
  realtimeTokenRoute,
  resetRateLimitsForTests,
} from "../server/realtime-token";

describe("Worker & OpenAI Realtime Session/Token API (WS-1)", () => {
  beforeEach(() => {
    resetRateLimitsForTests();
  });

  it("returns health status without leaking secrets", async () => {
    const res = await worker.fetch(new Request("https://ivritear.example.com/api/health"), {
      OPENAI_API_KEY: "sk-secret-value",
      OPENAI_REALTIME_MODEL: "gpt-realtime-2.1-mini",
    });
    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body).toEqual({
      ok: true,
      service: "ivritear",
      configured: true,
      model: "gpt-realtime-2.1-mini",
      revision: null,
    });
    expect(JSON.stringify(body)).not.toContain("sk-secret-value");
  });

  it("exchanges WebRTC SDP server-side via /api/realtime-session with native-script transcription prompt", async () => {
    const mockFetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      expect(String(input)).toBe("https://api.openai.com/v1/realtime/calls");
      const headers = init?.headers as Record<string, string>;
      expect(headers.Authorization).toBe("Bearer sk-test-key");
      const form = init?.body as FormData;
      expect(form.get("sdp")).toBe("v=0\r\nfake-offer\r\n");

      const session = JSON.parse(String(form.get("session")));
      expect(session.type).toBe("realtime");
      expect(session.model).toBe("gpt-realtime-2.1-mini");
      expect(session.audio.input.transcription.model).toBe("gpt-4o-mini-transcribe");
      expect(session.audio.input.transcription.prompt).toBe(NATIVE_SCRIPT_TRANSCRIPTION_PROMPT);
      expect(session.audio.input.turn_detection.create_response).toBe(false);
      expect(session.audio.input.turn_detection.silence_duration_ms).toBe(420);
      expect(session.audio.output.speed).toBe(1.15);

      return new Response("v=0\r\nfake-answer", { status: 201 });
    });

    const req = new Request("https://ivritear.example.com/api/realtime-session", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Origin: "https://ivritear.example.com",
      },
      body: JSON.stringify({
        sdp: "v=0\r\nfake-offer",
        targetLanguage: "en",
        speed: 1.15,
      }),
    });

    const res = await realtimeSessionRoute(
      req,
      { OPENAI_API_KEY: "sk-test-key", OPENAI_REALTIME_MODEL: "gpt-realtime-2.1-mini" },
      mockFetch as unknown as typeof fetch,
    );

    expect(res.status).toBe(200);
    const data = await res.json();
    expect(data.answerSdp).toBe("v=0\r\nfake-answer");
    expect(data.model).toBe("gpt-realtime-2.1-mini");
  });

  it("rejects invalid SDP payloads on /api/realtime-session with 400", async () => {
    const req = new Request("https://ivritear.example.com/api/realtime-session", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ sdp: "not-sdp" }),
    });
    const res = await realtimeSessionRoute(req, { OPENAI_API_KEY: "sk-test-key" });
    expect(res.status).toBe(400);
  });

  it("mints a GA OpenAI client_secret with deterministic server_vad create_response=false", async () => {
    const mockFetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      expect(String(input)).toBe("https://api.openai.com/v1/realtime/client_secrets");
      const headers = init?.headers as Record<string, string>;
      expect(headers.Authorization).toBe("Bearer sk-test-key");
      expect(headers["OpenAI-Beta"]).toBeUndefined();

      const sent = JSON.parse(String(init?.body));
      expect(sent.session.type).toBe("realtime");
      expect(sent.session.model).toBe("gpt-realtime-2.1-mini");
      expect(sent.session.audio.input.turn_detection.create_response).toBe(false);
      expect(sent.session.audio.input.turn_detection.silence_duration_ms).toBe(420);
      expect(sent.session.audio.input.transcription.prompt).toContain("עברית");
      expect(sent.session.audio.input.noise_reduction.type).toBe("far_field");
      expect(sent.session.audio.output.speed).toBe(1.2);
      expect(sent.session.instructions).toContain("Russian");

      return new Response(
        JSON.stringify({ value: "ek_live_test_token", expires_at: 1799999999 }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    });

    const req = new Request("https://ivritear.example.com/api/realtime-token", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Origin: "https://ivritear.example.com",
      },
      body: JSON.stringify({ targetLanguage: "ru", speed: 1.2 }),
    });

    const res = await realtimeTokenRoute(
      req,
      { OPENAI_API_KEY: "sk-test-key", OPENAI_REALTIME_MODEL: "gpt-realtime-2.1-mini" },
      mockFetch as unknown as typeof fetch,
    );

    expect(res.status).toBe(200);
    expect(res.headers.get("Cache-Control")).toBe("no-store");
    const data = await res.json();
    expect(data).toEqual({
      clientSecret: "ek_live_test_token",
      expiresAt: 1799999999,
      model: "gpt-realtime-2.1-mini",
      targetLanguage: "ru",
      voice: "marin",
      speed: 1.2,
    });
  });

  it("falls back to the next realtime model when preferred model returns 404", async () => {
    const calls: string[] = [];
    const mockFetch = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
      const form = init?.body as FormData;
      const session = JSON.parse(String(form.get("session")));
      calls.push(session.model);
      if (calls.length === 1) {
        return new Response(JSON.stringify({ error: { message: "model not found" } }), {
          status: 404,
        });
      }
      return new Response("v=0\r\nfallback-answer", { status: 201 });
    });

    const req = new Request("https://ivritear.example.com/api/realtime-session", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ sdp: "v=0\r\noffer", targetLanguage: "en" }),
    });

    const res = await realtimeSessionRoute(
      req,
      { OPENAI_API_KEY: "sk-test", OPENAI_REALTIME_MODEL: "gpt-realtime-custom" },
      mockFetch as unknown as typeof fetch,
    );

    expect(res.status).toBe(200);
    expect(calls).toEqual(["gpt-realtime-custom", "gpt-realtime-2.1-mini"]);
    const data = await res.json();
    expect(data.model).toBe("gpt-realtime-2.1-mini");
  });

  it("rejects cross-origin requests with 403", async () => {
    const req = new Request("https://ivritear.example.com/api/realtime-session", {
      method: "POST",
      headers: { Origin: "https://evil.example.net" },
    });
    const res = await realtimeSessionRoute(req, { OPENAI_API_KEY: "sk-test" });
    expect(res.status).toBe(403);
  });

  it("returns 503 when OPENAI_API_KEY is missing", async () => {
    const req = new Request("https://ivritear.example.com/api/realtime-session", {
      method: "POST",
    });
    const res = await realtimeSessionRoute(req, {});
    expect(res.status).toBe(503);
    const body = await res.json();
    expect(body.error).toContain("OPENAI_API_KEY");
  });

  it("enforces per-IP rate limiting with 429", async () => {
    const mockFetch = vi.fn(
      async () => new Response("v=0\r\nok-answer", { status: 201 }),
    );
    let lastStatus = 200;
    for (let i = 0; i < 41; i += 1) {
      const req = new Request("https://ivritear.example.com/api/realtime-session", {
        method: "POST",
        headers: { "CF-Connecting-IP": "203.0.113.10", "Content-Type": "application/json" },
        body: JSON.stringify({ sdp: "v=0\r\noffer" }),
      });
      const res = await realtimeSessionRoute(
        req,
        { OPENAI_API_KEY: "sk-test" },
        mockFetch as unknown as typeof fetch,
      );
      lastStatus = res.status;
    }
    expect(lastStatus).toBe(429);
  });

  it("clamps voice speed safely and builds Hebrew-only instructions", () => {
    expect(clampVoiceSpeed(0.2)).toBe(0.95);
    expect(clampVoiceSpeed(2.5)).toBe(1.35);
    expect(clampVoiceSpeed(undefined)).toBe(1.15);
    expect(buildInterpreterInstructions("en")).toContain("ONLY spoken Hebrew");
    const payload = buildClientSecretPayload({
      model: "gpt-realtime-2.1-mini",
      transcribeModel: "gpt-4o-mini-transcribe",
      targetLanguage: "en",
      voice: "marin",
      speed: 1.15,
      nearField: true,
    });
    expect(payload.session.audio.input.noise_reduction.type).toBe("near_field");
  });
});
