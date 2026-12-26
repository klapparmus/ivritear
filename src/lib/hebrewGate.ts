import type { TargetLanguage } from "../../server/realtime-token";

const HEBREW_LETTER_RE = /[\u05D0-\u05EA]/;
const HEBREW_LETTERS_GLOBAL_RE = /[\u05D0-\u05EA]/g;
const HEBREW_BLOCK_GLOBAL_RE = /[\u0590-\u05FF]+/g;
const CYRILLIC_LETTER_RE = /[\u0400-\u04FF]/;
const LATIN_LETTER_RE = /[A-Za-z]/;

export type DetectedScript =
  | "hebrew"
  | "mixed-hebrew"
  | "russian"
  | "english"
  | "other"
  | "empty";

export interface InputClassification {
  shouldTranslate: boolean;
  detectedScript: DetectedScript;
  hebrewCharCount: number;
}

/**
 * Returns true if the transcript contains at least one Hebrew alphabet letter (Alef-Tav).
 */
export function containsHebrew(text: string): boolean {
  return HEBREW_LETTER_RE.test(text);
}

/**
 * Classifies a transcribed audio turn to deterministically gate OpenAI Realtime responses.
 * Pure English (Latin) and pure Russian (Cyrillic) turns return shouldTranslate=false so the
 * client never invokes response.create and the Bluetooth headset stays 100% silent.
 */
export function classifyInputTranscript(rawText: string): InputClassification {
  const text = String(rawText || "").trim();
  if (!text) {
    return { shouldTranslate: false, detectedScript: "empty", hebrewCharCount: 0 };
  }

  const hebrewMatches = text.match(HEBREW_LETTERS_GLOBAL_RE);
  const hebrewCharCount = hebrewMatches ? hebrewMatches.length : 0;
  const hasCyrillic = CYRILLIC_LETTER_RE.test(text);
  const hasLatin = LATIN_LETTER_RE.test(text);

  if (hebrewCharCount > 0) {
    const isMixed = hasCyrillic || hasLatin;
    return {
      shouldTranslate: true,
      detectedScript: isMixed ? "mixed-hebrew" : "hebrew",
      hebrewCharCount,
    };
  }

  if (hasCyrillic) {
    return { shouldTranslate: false, detectedScript: "russian", hebrewCharCount: 0 };
  }

  if (hasLatin) {
    return { shouldTranslate: false, detectedScript: "english", hebrewCharCount: 0 };
  }

  return { shouldTranslate: false, detectedScript: "other", hebrewCharCount: 0 };
}

/**
 * Ensures the live caption display shows translation text only — zero Hebrew script clutter.
 */
export function sanitizeTranslationCaption(text: string): string {
  return String(text || "")
    .replace(HEBREW_BLOCK_GLOBAL_RE, " ")
    .replace(/\(\s*\)/g, "")
    .replace(/\s+([.,!?;:])/g, "$1")
    .replace(/\s{2,}/g, " ")
    .trim();
}

/**
 * Builds a concise, low-latency per-turn instruction for response.create so translated speech
 * arrives quickly in sync in the user's Bluetooth ear-piece.
 */
export function buildTurnTranslationPrompt(
  targetLanguage: TargetLanguage,
  isMixedUtterance: boolean,
): string {
  const lang = targetLanguage === "ru" ? "Russian" : "English";
  if (isMixedUtterance) {
    return `Translate ONLY the Hebrew portion of the latest utterance into crisp, natural spoken ${lang}. Completely skip any English or Russian words. Speak quickly with zero preamble or commentary.`;
  }
  return `Translate the latest Hebrew utterance into crisp, natural spoken ${lang}. Speak directly and briskly with zero preamble, greetings, or commentary.`;
}
