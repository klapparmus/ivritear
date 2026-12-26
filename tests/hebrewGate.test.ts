import { describe, expect, it } from "vitest";
import {
  buildTurnTranslationPrompt,
  classifyInputTranscript,
  containsHebrew,
  sanitizeTranslationCaption,
} from "../src/lib/hebrewGate";
import { isBluetoothMicLabel, selectPreferredRoomMic } from "../src/lib/audioDevices";

describe("Deterministic Hebrew-Only Gate & Audio Device Selection (WS-2)", () => {
  it("passes pure Hebrew utterances for translation", () => {
    expect(containsHebrew("שלום, מתי אנחנו נפגשים?")).toBe(true);
    const result = classifyInputTranscript("שלום, מתי אנחנו נפגשים?");
    expect(result.shouldTranslate).toBe(true);
    expect(result.detectedScript).toBe("hebrew");
    expect(result.hebrewCharCount).toBeGreaterThan(5);
  });

  it("strictly ignores pure Russian utterances", () => {
    const result = classifyInputTranscript("Привет, как дела? Мы скоро выходим.");
    expect(result.shouldTranslate).toBe(false);
    expect(result.detectedScript).toBe("russian");
  });

  it("strictly ignores pure English utterances", () => {
    const result = classifyInputTranscript("Hey, let's meet near the main entrance at six.");
    expect(result.shouldTranslate).toBe(false);
    expect(result.detectedScript).toBe("english");
  });

  it("strictly ignores mixed Russian + English with zero Hebrew", () => {
    const result = classifyInputTranscript("Okay давай потом созвонимся, see you soon!");
    expect(result.shouldTranslate).toBe(false);
    expect(result.detectedScript).toBe("russian");
  });

  it("detects mixed Hebrew + English/Russian turns and instructs translating ONLY Hebrew", () => {
    const result = classifyInputTranscript("Wait רגע, מה השעה עכשיו?");
    expect(result.shouldTranslate).toBe(true);
    expect(result.detectedScript).toBe("mixed-hebrew");
    const prompt = buildTurnTranslationPrompt("en", true);
    expect(prompt).toContain("ONLY the Hebrew portion");
  });

  it("strips any stray Hebrew characters from displayed captions", () => {
    expect(sanitizeTranslationCaption("Let's go now (בוא נלך)!")).toBe("Let's go now!");
    expect(sanitizeTranslationCaption("  Are we meeting at six?  ")).toBe(
      "Are we meeting at six?",
    );
    expect(sanitizeTranslationCaption("שלום")).toBe("");
  });

  it("prioritizes built-in phone mic over Bluetooth headset mic for room pickup", () => {
    expect(isBluetoothMicLabel("Galaxy Buds2 Pro Hands-Free")).toBe(true);
    expect(isBluetoothMicLabel("Built-in Microphone")).toBe(false);

    const chosen = selectPreferredRoomMic([
      { deviceId: "bt-1", label: "Sony WF-1000XM5 Bluetooth", isBluetooth: true },
      { deviceId: "phone-1", label: "Built-in Microphone", isBluetooth: false },
    ]);
    expect(chosen?.deviceId).toBe("phone-1");
  });
});
