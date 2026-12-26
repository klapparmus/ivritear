import type { TargetLanguage } from "../../server/realtime-token";

/**
 * Plays a short, clear audio check into the user's connected Bluetooth headset
 * so volume and ear-piece routing can be confirmed before live listening starts.
 */
export async function playHeadsetVoiceCheck(targetLanguage: TargetLanguage): Promise<void> {
  // Soft two-note chime via Web Audio API so audio routing activates immediately
  try {
    const AudioCtx =
      window.AudioContext ||
      (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
    if (AudioCtx) {
      const ctx = new AudioCtx();
      if (ctx.state === "suspended") {
        await ctx.resume();
      }
      const now = ctx.currentTime;
      const notes = [523.25, 659.25];
      notes.forEach((freq, idx) => {
        const osc = ctx.createOscillator();
        const gain = ctx.createGain();
        osc.type = "sine";
        osc.frequency.setValueAtTime(freq, now + idx * 0.14);
        gain.gain.setValueAtTime(0.001, now + idx * 0.14);
        gain.gain.exponentialRampToValueAtTime(0.12, now + idx * 0.14 + 0.03);
        gain.gain.exponentialRampToValueAtTime(0.001, now + idx * 0.14 + 0.14);
        osc.connect(gain);
        gain.connect(ctx.destination);
        osc.start(now + idx * 0.14);
        osc.stop(now + idx * 0.14 + 0.15);
      });
      window.setTimeout(() => {
        void ctx.close().catch(() => {});
      }, 450);
    }
  } catch {
    // Non-fatal if Web Audio is unavailable in test environment
  }

  if (typeof window !== "undefined" && "speechSynthesis" in window) {
    try {
      window.speechSynthesis.cancel();
      const sample =
        targetLanguage === "ru"
          ? "Проверка гарнитуры. Перевод только с иврита готов."
          : "Headset check. Live Hebrew-only translation is ready.";
      const utterance = new SpeechSynthesisUtterance(sample);
      utterance.lang = targetLanguage === "ru" ? "ru-RU" : "en-US";
      utterance.rate = 1.08;
      window.speechSynthesis.speak(utterance);
    } catch {
      // Non-fatal fallback if speechSynthesis is blocked
    }
  }
}
