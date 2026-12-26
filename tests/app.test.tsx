import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import App from "../src/App";
import type {
  IvritEarRealtimeClient,
  RealtimeClientCallbacks,
  RealtimeClientConfig,
} from "../src/lib/realtimeClient";

describe("IvritEar PWA UI & Interaction States (WS-3)", () => {
  it("renders Ready screen with Headset Check, EN|RU toggle, Screen Awake default On, and privacy note", async () => {
    render(<App />);
    expect(screen.getByText("IvritEar")).toBeInTheDocument();
    expect(screen.getByText("Ready for Hebrew")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Test Headset Voice/i })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Start Listening/i })).toBeInTheDocument();
    expect(screen.getByRole("switch")).toHaveAttribute("aria-checked", "true");
    expect(screen.getByText(/Audio is streamed live and never saved/i)).toBeInTheDocument();
    await act(async () => {});
  });

  it("transitions through Connecting -> Listening -> Translation-only captions -> Mute -> Clear -> Pause", async () => {
    let capturedCallbacks: RealtimeClientCallbacks | null = null;
    const stopSpy = vi.fn();
    const muteSpy = vi.fn();
    const prefsSpy = vi.fn();

    const factory = (_cfg: RealtimeClientConfig, cbs: RealtimeClientCallbacks) => {
      capturedCallbacks = cbs;
      return {
        start: async () => {
          cbs.onStatusChange("connecting", "Connecting live audio...");
          cbs.onStatusChange("listening");
        },
        stop: stopSpy,
        setMuted: muteSpy,
        updatePreferences: prefsSpy,
      } as unknown as IvritEarRealtimeClient;
    };

    render(<App clientFactory={factory} />);

    fireEvent.click(screen.getByRole("button", { name: /Start Listening/i }));

    await waitFor(() => {
      expect(screen.getByText(/Listening · Hebrew Only/i)).toBeInTheDocument();
    });

    // Ignored Russian/English speech increments counter without rendering text
    act(() => {
      capturedCallbacks!.onIgnoredSpeech("russian");
      capturedCallbacks!.onIgnoredSpeech("english");
    });
    await waitFor(() => {
      expect(screen.getByText(/2 EN\/RU phrases ignored/i)).toBeInTheDocument();
    });

    // Translated caption streams cleanly (translation-only)
    act(() => {
      capturedCallbacks!.onCaptionUpdate({
        id: "resp_1",
        text: "Are we still meeting at six near the main entrance?",
        isFinal: true,
        timestamp: Date.now(),
      });
    });
    await waitFor(() => {
      expect(
        screen.getByText("Are we still meeting at six near the main entrance?"),
      ).toBeInTheDocument();
    });

    // Switch output language to Russian live
    fireEvent.click(screen.getByRole("button", { name: "RU" }));
    expect(prefsSpy).toHaveBeenCalledWith({ targetLanguage: "ru" });

    // Mute voice
    fireEvent.click(screen.getByRole("button", { name: /Mute headset voice/i }));
    expect(muteSpy).toHaveBeenCalledWith(true);
    expect(screen.getByText("Voice Muted")).toBeInTheDocument();

    // Clear captions
    fireEvent.click(screen.getByRole("button", { name: /Clear screen/i }));
    expect(
      screen.queryByText("Are we still meeting at six near the main entrance?"),
    ).not.toBeInTheDocument();

    // Pause returns to Ready screen cleanly
    fireEvent.click(screen.getByRole("button", { name: /Pause Listening/i }));
    expect(stopSpy).toHaveBeenCalled();
    expect(screen.getByText("Ready for Hebrew")).toBeInTheDocument();
  });

  it("shows clear recovery banner with Try Again when microphone permission is denied", async () => {
    const factory = (_cfg: RealtimeClientConfig, cbs: RealtimeClientCallbacks) =>
      ({
        start: async () => {
          cbs.onStatusChange(
            "error",
            "Microphone access is blocked. Allow microphone in Chrome site settings, then tap Try Again.",
          );
        },
        stop: vi.fn(),
        setMuted: vi.fn(),
        updatePreferences: vi.fn(),
      }) as unknown as IvritEarRealtimeClient;

    render(<App clientFactory={factory} />);
    fireEvent.click(screen.getByRole("button", { name: /Start Listening/i }));

    await waitFor(() => {
      expect(screen.getByRole("alert")).toHaveTextContent(/Microphone access is blocked/i);
    });
    expect(screen.getByRole("button", { name: /Try Again/i })).toBeInTheDocument();
  });
});
