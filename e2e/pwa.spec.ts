import { expect, test } from "@playwright/test";

test.describe("IvritEar Android PWA Black-Box E2E", () => {
  test("serves installable PWA manifest, icons, service worker, and dark mobile UI", async ({
    page,
    request,
  }) => {
    const manifestRes = await request.get("/manifest.webmanifest");
    expect(manifestRes.ok()).toBe(true);
    const manifest = await manifestRes.json();
    expect(manifest.short_name).toBe("IvritEar");
    expect(manifest.display).toBe("standalone");
    expect(manifest.icons.length).toBeGreaterThanOrEqual(3);

    for (const icon of manifest.icons) {
      const iconRes = await request.get(icon.src);
      expect(iconRes.ok()).toBe(true);
    }

    const swRes = await request.get("/sw.js");
    expect(swRes.ok()).toBe(true);
    expect(await swRes.text()).toContain("/api/");

    await page.goto("/");
    await expect(page.getByRole("heading", { name: "IvritEar" })).toBeVisible();
    await expect(page.getByText("Ready for Hebrew")).toBeVisible();
    await expect(page.getByRole("button", { name: "Start Listening" })).toBeVisible();
    await expect(page.getByRole("button", { name: "Test Headset Voice" })).toBeVisible();
    await expect(page.getByRole("switch")).toHaveAttribute("aria-checked", "true");

    // Verify no horizontal overflow on Android mobile viewport
    const overflow = await page.evaluate(
      () => document.documentElement.scrollWidth > document.documentElement.clientWidth,
    );
    expect(overflow).toBe(false);
  });

  test("ignores Russian and English phrases, translates Hebrew into translation-only captions, and supports Mute/Clear/Pause", async ({
    page,
  }) => {
    // Inject deterministic browser-side WebRTC + Mic mock so E2E verifies full live pipeline
    await page.addInitScript(() => {
      const sentEvents: Array<Record<string, unknown>> = [];
      (window as unknown as { __SENT_EVENTS__: typeof sentEvents }).__SENT_EVENTS__ = sentEvents;

      const fakeTrack = {
        kind: "audio",
        label: "Built-in Phone Microphone",
        stop: () => {},
        getSettings: () => ({ deviceId: "phone-built-in" }),
      };
      const fakeStream = {
        getAudioTracks: () => [fakeTrack],
        getTracks: () => [fakeTrack],
      };

      Object.defineProperty(navigator, "mediaDevices", {
        configurable: true,
        value: {
          getUserMedia: async () => fakeStream,
          enumerateDevices: async () => [
            {
              kind: "audioinput",
              deviceId: "bt-headset",
              label: "Galaxy Buds Hands-Free",
            },
            {
              kind: "audioinput",
              deviceId: "phone-built-in",
              label: "Built-in Phone Microphone",
            },
          ],
        },
      });

      class MockDataChannel {
        readyState = "open";
        onopen: (() => void) | null = null;
        onmessage: ((ev: { data: string }) => void) | null = null;
        onclose: (() => void) | null = null;
        send(raw: string) {
          const parsed = JSON.parse(raw);
          sentEvents.push(parsed);
          if (parsed.type === "response.create") {
            setTimeout(() => {
              this.onmessage?.({ data: JSON.stringify({ type: "response.created" }) });
              this.onmessage?.({
                data: JSON.stringify({
                  type: "response.output_audio_transcript.delta",
                  response_id: "resp_e2e_1",
                  delta: "Are we meeting at six near the entrance?",
                }),
              });
              this.onmessage?.({
                data: JSON.stringify({
                  type: "response.output_audio_transcript.done",
                  response_id: "resp_e2e_1",
                  transcript: "Are we meeting at six near the entrance?",
                }),
              });
              this.onmessage?.({ data: JSON.stringify({ type: "response.done" }) });
            }, 30);
          }
        }
        close() {
          this.readyState = "closed";
        }
      }

      class MockPeerConnection {
        connectionState = "connected";
        ontrack: ((ev: { streams: unknown[] }) => void) | null = null;
        onconnectionstatechange: (() => void) | null = null;
        dc = new MockDataChannel();
        addTrack() {}
        createDataChannel() {
          (window as unknown as { __MOCK_DC__: MockDataChannel }).__MOCK_DC__ = this.dc;
          return this.dc;
        }
        async createOffer() {
          return { type: "offer", sdp: "v=0\r\nmock-offer" };
        }
        async setLocalDescription() {}
        async setRemoteDescription() {
          setTimeout(() => {
            this.dc.onopen?.();
          }, 20);
        }
        close() {
          this.connectionState = "closed";
        }
      }

      (window as unknown as { RTCPeerConnection: unknown }).RTCPeerConnection = MockPeerConnection;
    });

    await page.route("**/api/realtime-session", async (route) => {
      await route.fulfill({
        status: 200,
        contentType: "application/json",
        body: JSON.stringify({
          answerSdp: "v=0\r\nmock-answer",
          model: "gpt-realtime-2.1-mini",
          targetLanguage: "en",
          voice: "marin",
          speed: 1.15,
        }),
      });
    });

    await page.goto("/");
    await page.getByRole("button", { name: "Start Listening" }).click();

    await expect(page.getByText("Listening · Hebrew Only")).toBeVisible();

    // Simulate Russian and English utterances silently ignored via ignore_non_hebrew tool
    await page.evaluate(() => {
      const dc = (window as unknown as { __MOCK_DC__: { onmessage: (ev: { data: string }) => void } }).__MOCK_DC__;
      dc.onmessage({
        data: JSON.stringify({
          type: "response.function_call_arguments.done",
          name: "ignore_non_hebrew",
          arguments: JSON.stringify({ language: "russian" }),
        }),
      });
      dc.onmessage({ data: JSON.stringify({ type: "response.done" }) });
      dc.onmessage({
        data: JSON.stringify({
          type: "response.function_call_arguments.done",
          name: "ignore_non_hebrew",
          arguments: JSON.stringify({ language: "english" }),
        }),
      });
      dc.onmessage({ data: JSON.stringify({ type: "response.done" }) });
    });

    await expect(page.getByText("2 EN/RU phrases ignored")).toBeVisible();
    await expect(page.getByText(/Привет|Sounds good/)).toHaveCount(0);

    // Simulate instant Hebrew translation streaming directly
    await page.evaluate(() => {
      const dc = (window as unknown as { __MOCK_DC__: { onmessage: (ev: { data: string }) => void } }).__MOCK_DC__;
      dc.onmessage({ data: JSON.stringify({ type: "output_audio_buffer.started" }) });
      dc.onmessage({
        data: JSON.stringify({
          type: "response.output_audio_transcript.delta",
          response_id: "resp_e2e_1",
          delta: "Are we meeting at six near the entrance?",
        }),
      });
      dc.onmessage({
        data: JSON.stringify({
          type: "response.output_audio_transcript.done",
          response_id: "resp_e2e_1",
          transcript: "Are we meeting at six near the entrance?",
        }),
      });
      dc.onmessage({ data: JSON.stringify({ type: "response.done" }) });
      dc.onmessage({ data: JSON.stringify({ type: "output_audio_buffer.stopped" }) });
    });

    await expect(page.getByText("Are we meeting at six near the entrance?")).toBeVisible();
    // Verify ZERO Hebrew text appears anywhere on screen
    const bodyText = await page.locator("main").innerText();
    expect(/[\u0590-\u05FF]/.test(bodyText)).toBe(false);

    // Mute voice, clear screen, pause listening
    await page.getByRole("button", { name: "Mute headset voice" }).click();
    await expect(page.getByText("Voice Muted")).toBeVisible();

    await page.getByRole("button", { name: "Clear screen" }).click();
    await expect(page.getByText("Are we meeting at six near the entrance?")).toHaveCount(0);

    await page.getByRole("button", { name: "Pause Listening" }).click();
    await expect(page.getByText("Ready for Hebrew")).toBeVisible();
  });
});
