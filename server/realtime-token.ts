export type TargetLanguage = "en" | "ru";

export interface WorkerEnv {
  ASSETS?: { fetch(request: Request): Promise<Response> };
  OPENAI_API_KEY?: string;
  OPENAI_REALTIME_MODEL?: string;
  OPENAI_TRANSCRIBE_MODEL?: string;
  OPENAI_REALTIME_VOICE?: string;
  ALLOWED_ORIGINS?: string;
  REVISION_SHA?: string;
}

export interface TokenRequestBody {
  targetLanguage?: TargetLanguage;
  speed?: number;
  voice?: string;
  nearField?: boolean;
}

export interface SessionRequestBody extends TokenRequestBody {
  sdp?: string;
}

const DEFAULT_MODEL_FALLBACKS = [
  "gpt-realtime-2.1-mini",
  "gpt-realtime-mini",
  "gpt-realtime-2.1",
  "gpt-realtime",
] as const;

const ALLOWED_VOICES = new Set([
  "marin",
  "cedar",
  "alloy",
  "ash",
  "ballad",
  "coral",
  "echo",
  "sage",
  "shimmer",
  "verse",
]);

/**
 * Prevents gpt-4o-mini-transcribe from romanizing short Hebrew words (e.g. "שלום" -> "Shalom"),
 * while preserving Cyrillic for Russian and Latin for English so our Hebrew-script gate is exact.
 */
export const NATIVE_SCRIPT_TRANSCRIPTION_PROMPT =
  "Transcribe verbatim in each spoken language's native script only: Hebrew in Hebrew letters (עברית, שלום, תודה, רגע, מה נשמע), Russian in Cyrillic (привет, хорошо), English in Latin. Never transliterate or romanize Hebrew into Latin letters.";

const BASE_HEADERS: Record<string, string> = {
  "Content-Type": "application/json",
  "Cache-Control": "no-store",
  "X-Content-Type-Options": "nosniff",
};

const RATE_LIMIT_WINDOW_MS = 60_000;
const RATE_LIMIT_MAX_REQUESTS = 40;
const ipBuckets = new Map<string, { windowStart: number; count: number }>();

export function resetRateLimitsForTests(): void {
  ipBuckets.clear();
}

function jsonReply(
  body: unknown,
  status = 200,
  extraHeaders: Record<string, string> = {},
): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { ...BASE_HEADERS, ...extraHeaders },
  });
}

function sanitizeErrorDetail(text: unknown): string {
  return String(text || "")
    .replace(/Bearer\s+[A-Za-z0-9._-]+/gi, "Bearer [redacted]")
    .replace(/sk-[A-Za-z0-9._-]+/g, "[redacted-key]")
    .replace(/ek_[A-Za-z0-9._-]+/g, "[redacted-token]")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 220);
}

export function buildInterpreterInstructions(targetLanguage: TargetLanguage): string {
  const languageName = targetLanguage === "ru" ? "Russian" : "English";
  return [
    `You are a live simultaneous ear-piece interpreter translating ONLY spoken Hebrew into natural spoken ${languageName}.`,
    "Strict rules:",
    `1. Translate ONLY Hebrew words and phrases into concise, idiomatic ${languageName} at a brisk conversational pace so the listener can respond right away.`,
    "2. Completely ignore any English or Russian words, phrases, or sentences. If an utterance contains mixed languages, translate ONLY the Hebrew portion.",
    "3. Never answer questions, never greet, never add commentary, explanations, apologies, or filler words. Output ONLY the direct translation.",
    "4. Never output Hebrew characters or transliteration.",
  ].join(" ");
}

export function clampVoiceSpeed(speed: unknown): number {
  const num = Number(speed);
  if (!Number.isFinite(num)) return 1.15;
  return Math.min(1.35, Math.max(0.95, Math.round(num * 100) / 100));
}

export function resolveVoice(requested: unknown, envVoice?: string): string {
  const candidate =
    typeof requested === "string" && requested.trim()
      ? requested.trim().toLowerCase()
      : typeof envVoice === "string" && envVoice.trim()
        ? envVoice.trim().toLowerCase()
        : "marin";
  return ALLOWED_VOICES.has(candidate) ? candidate : "marin";
}

function getCorsContext(request: Request, env: WorkerEnv) {
  const url = new URL(request.url);
  const origin = request.headers.get("Origin");
  const allowlist = String(env.ALLOWED_ORIGINS || "")
    .split(",")
    .map((item) => item.trim())
    .filter(Boolean);
  const allowedOrigin = Boolean(
    origin && (origin === url.origin || allowlist.includes(origin)),
  );
  const corsHeaders: Record<string, string> =
    allowedOrigin && origin
      ? {
          "Access-Control-Allow-Origin": origin,
          "Access-Control-Allow-Methods": "POST, OPTIONS",
          "Access-Control-Allow-Headers": "Content-Type",
          Vary: "Origin",
        }
      : {};
  return { origin, allowedOrigin, corsHeaders };
}

function checkRateLimit(request: Request, now = Date.now()): boolean {
  const ip =
    request.headers.get("CF-Connecting-IP") ||
    request.headers.get("X-Forwarded-For")?.split(",")[0]?.trim() ||
    "local";
  const existing = ipBuckets.get(ip);
  if (!existing || now - existing.windowStart >= RATE_LIMIT_WINDOW_MS) {
    ipBuckets.set(ip, { windowStart: now, count: 1 });
    return true;
  }
  existing.count += 1;
  return existing.count <= RATE_LIMIT_MAX_REQUESTS;
}

export function buildRealtimeSessionConfig(options: {
  model: string;
  transcribeModel: string;
  targetLanguage: TargetLanguage;
  voice: string;
  speed: number;
  nearField: boolean;
}) {
  return {
    type: "realtime",
    model: options.model,
    instructions: buildInterpreterInstructions(options.targetLanguage),
    audio: {
      input: {
        noise_reduction: {
          type: options.nearField ? "near_field" : "far_field",
        },
        transcription: {
          model: options.transcribeModel,
          prompt: NATIVE_SCRIPT_TRANSCRIPTION_PROMPT,
        },
        turn_detection: {
          type: "server_vad",
          create_response: false,
          interrupt_response: false,
          threshold: 0.45,
          prefix_padding_ms: 250,
          silence_duration_ms: 420,
        },
      },
      output: {
        voice: options.voice,
        speed: options.speed,
      },
    },
  };
}

export function buildClientSecretPayload(options: {
  model: string;
  transcribeModel: string;
  targetLanguage: TargetLanguage;
  voice: string;
  speed: number;
  nearField: boolean;
}) {
  return {
    expires_after: {
      anchor: "created_at",
      seconds: 600,
    },
    session: buildRealtimeSessionConfig(options),
  };
}

export function healthRoute(env: WorkerEnv): Response {
  const model = (env.OPENAI_REALTIME_MODEL || DEFAULT_MODEL_FALLBACKS[0]).trim();
  return jsonReply({
    ok: true,
    service: "ivritear",
    configured: Boolean(env.OPENAI_API_KEY && env.OPENAI_API_KEY.trim().length > 0),
    model,
    revision: env.REVISION_SHA || null,
  });
}

function validatePostGuards(request: Request, env: WorkerEnv) {
  const { origin, allowedOrigin, corsHeaders } = getCorsContext(request, env);

  if (origin && !allowedOrigin) {
    return { errorResponse: jsonReply({ error: "Origin not allowed." }, 403), corsHeaders };
  }

  if (request.headers.get("Sec-Fetch-Site") === "cross-site" && !allowedOrigin) {
    return {
      errorResponse: jsonReply({ error: "Cross-site requests are not allowed." }, 403),
      corsHeaders,
    };
  }

  if (request.method === "OPTIONS") {
    const reqMethod = request.headers.get("Access-Control-Request-Method");
    if (reqMethod && reqMethod !== "POST") {
      return {
        errorResponse: jsonReply({ error: "Method not allowed." }, 405, {
          Allow: "POST, OPTIONS",
          ...corsHeaders,
        }),
        corsHeaders,
      };
    }
    return {
      errorResponse: new Response(null, {
        status: 204,
        headers: { Allow: "POST, OPTIONS", ...corsHeaders },
      }),
      corsHeaders,
    };
  }

  if (request.method !== "POST") {
    return {
      errorResponse: jsonReply({ error: "Method not allowed." }, 405, {
        Allow: "POST, OPTIONS",
        ...corsHeaders,
      }),
      corsHeaders,
    };
  }

  if (!checkRateLimit(request)) {
    return {
      errorResponse: jsonReply(
        { error: "Too many live session requests. Wait a minute and try again." },
        429,
        corsHeaders,
      ),
      corsHeaders,
    };
  }

  const apiKey = typeof env.OPENAI_API_KEY === "string" ? env.OPENAI_API_KEY.trim() : "";
  if (!apiKey) {
    return {
      errorResponse: jsonReply(
        {
          error:
            "Live translation is not configured yet. Add OPENAI_API_KEY to your Cloudflare Worker secrets.",
        },
        503,
        corsHeaders,
      ),
      corsHeaders,
    };
  }

  return { errorResponse: null, corsHeaders, apiKey };
}

/**
 * Unified server-side WebRTC SDP handshake (POST /api/realtime-session).
 * Browser posts its SDP offer to this same-origin Worker endpoint; Worker performs the
 * multipart/form-data POST to OpenAI /v1/realtime/calls and returns the SDP answer directly.
 * Eliminates browser cross-origin CORS fetches to api.openai.com on mobile networks and halves startup latency.
 */
export async function realtimeSessionRoute(
  request: Request,
  env: WorkerEnv = {},
  fetchImpl: typeof fetch = fetch,
): Promise<Response> {
  const guard = validatePostGuards(request, env);
  if (guard.errorResponse || !guard.apiKey) return guard.errorResponse!;
  const { corsHeaders, apiKey } = guard;

  let body: SessionRequestBody;
  try {
    const raw = await request.text();
    if (raw.length > 65_536) {
      return jsonReply({ error: "Session offer payload too large." }, 413, corsHeaders);
    }
    body = JSON.parse(raw) as SessionRequestBody;
  } catch {
    return jsonReply({ error: "Invalid JSON payload." }, 400, corsHeaders);
  }

  const rawSdp = typeof body?.sdp === "string" ? body.sdp : "";
  if (!rawSdp.trimStart().startsWith("v=0")) {
    return jsonReply({ error: "Valid WebRTC SDP offer is required." }, 400, corsHeaders);
  }
  const sdp = rawSdp.replace(/\r?\n/g, "\r\n").replace(/(?:\r\n)*$/, "\r\n");

  const targetLanguage: TargetLanguage = body.targetLanguage === "ru" ? "ru" : "en";
  const speed = clampVoiceSpeed(body.speed);
  const voice = resolveVoice(body.voice, env.OPENAI_REALTIME_VOICE);
  const nearField = body.nearField === true;
  const transcribeModel =
    (typeof env.OPENAI_TRANSCRIBE_MODEL === "string" && env.OPENAI_TRANSCRIBE_MODEL.trim()) ||
    "gpt-4o-mini-transcribe";

  const preferredModel =
    (typeof env.OPENAI_REALTIME_MODEL === "string" && env.OPENAI_REALTIME_MODEL.trim()) ||
    DEFAULT_MODEL_FALLBACKS[0];
  const modelCandidates = Array.from(new Set([preferredModel, ...DEFAULT_MODEL_FALLBACKS]));

  let upstreamRes: Response | null = null;
  let usedModel = preferredModel;
  let lastErrorDetail = "";

  for (let i = 0; i < modelCandidates.length; i += 1) {
    usedModel = modelCandidates[i];
    const sessionConfig = buildRealtimeSessionConfig({
      model: usedModel,
      transcribeModel,
      targetLanguage,
      voice,
      speed,
      nearField,
    });

    const formData = new FormData();
    formData.set("sdp", sdp);
    formData.set("session", JSON.stringify(sessionConfig));

    try {
      upstreamRes = await fetchImpl("https://api.openai.com/v1/realtime/calls", {
        method: "POST",
        headers: {
          Authorization: `Bearer ${apiKey}`,
        },
        body: formData,
      });
    } catch (err) {
      const detail = sanitizeErrorDetail(err instanceof Error ? err.message : "Network error");
      return jsonReply(
        { error: `Could not reach OpenAI Realtime service (${detail}).` },
        502,
        corsHeaders,
      );
    }

    if (upstreamRes.ok) {
      break;
    }

    try {
      const rawErr = await upstreamRes.text();
      try {
        const parsedErr = JSON.parse(rawErr) as { error?: { message?: string } };
        lastErrorDetail = sanitizeErrorDetail(parsedErr?.error?.message || rawErr);
      } catch {
        lastErrorDetail = sanitizeErrorDetail(rawErr);
      }
    } catch {
      lastErrorDetail = upstreamRes.statusText || "Upstream error";
    }

    const shouldFallback =
      upstreamRes.status === 404 ||
      (upstreamRes.status === 400 && /model/i.test(lastErrorDetail));
    if (!shouldFallback || i === modelCandidates.length - 1) {
      return jsonReply(
        {
          error: `OpenAI Realtime session error (HTTP ${upstreamRes.status}): ${lastErrorDetail}`,
        },
        502,
        corsHeaders,
      );
    }
  }

  if (!upstreamRes || !upstreamRes.ok) {
    return jsonReply(
      { error: `OpenAI Realtime session error: ${lastErrorDetail || "Unavailable"}` },
      502,
      corsHeaders,
    );
  }

  const answerSdp = await upstreamRes.text();
  if (!answerSdp || !answerSdp.trim().startsWith("v=0")) {
    return jsonReply(
      { error: "OpenAI returned an invalid WebRTC SDP answer." },
      502,
      corsHeaders,
    );
  }

  return jsonReply(
    {
      answerSdp,
      model: usedModel,
      targetLanguage,
      voice,
      speed,
    },
    200,
    corsHeaders,
  );
}

export async function realtimeTokenRoute(
  request: Request,
  env: WorkerEnv = {},
  fetchImpl: typeof fetch = fetch,
): Promise<Response> {
  const guard = validatePostGuards(request, env);
  if (guard.errorResponse || !guard.apiKey) return guard.errorResponse!;
  const { corsHeaders, apiKey } = guard;

  let body: TokenRequestBody = {};
  const contentType = (request.headers.get("Content-Type") || "").toLowerCase();
  if (contentType.includes("application/json")) {
    try {
      const raw = await request.text();
      if (raw.length > 4096) {
        return jsonReply({ error: "Request body too large." }, 413, corsHeaders);
      }
      if (raw.trim().length > 0) {
        const parsed = JSON.parse(raw);
        if (parsed && typeof parsed === "object") {
          body = parsed as TokenRequestBody;
        }
      }
    } catch {
      return jsonReply({ error: "Invalid JSON payload." }, 400, corsHeaders);
    }
  }

  const targetLanguage: TargetLanguage = body.targetLanguage === "ru" ? "ru" : "en";
  const speed = clampVoiceSpeed(body.speed);
  const voice = resolveVoice(body.voice, env.OPENAI_REALTIME_VOICE);
  const nearField = body.nearField === true;
  const transcribeModel =
    (typeof env.OPENAI_TRANSCRIBE_MODEL === "string" && env.OPENAI_TRANSCRIBE_MODEL.trim()) ||
    "gpt-4o-mini-transcribe";

  const preferredModel =
    (typeof env.OPENAI_REALTIME_MODEL === "string" && env.OPENAI_REALTIME_MODEL.trim()) ||
    DEFAULT_MODEL_FALLBACKS[0];
  const modelCandidates = Array.from(new Set([preferredModel, ...DEFAULT_MODEL_FALLBACKS]));

  let upstreamRes: Response | null = null;
  let usedModel = preferredModel;
  let lastErrorDetail = "";

  for (let i = 0; i < modelCandidates.length; i += 1) {
    usedModel = modelCandidates[i];
    const payload = buildClientSecretPayload({
      model: usedModel,
      transcribeModel,
      targetLanguage,
      voice,
      speed,
      nearField,
    });

    try {
      upstreamRes = await fetchImpl("https://api.openai.com/v1/realtime/client_secrets", {
        method: "POST",
        headers: {
          Authorization: `Bearer ${apiKey}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify(payload),
      });
    } catch (err) {
      const detail = sanitizeErrorDetail(err instanceof Error ? err.message : "Network error");
      return jsonReply(
        {
          error: `Could not reach OpenAI Realtime service (${detail}).`,
        },
        502,
        corsHeaders,
      );
    }

    if (upstreamRes.ok) {
      break;
    }

    try {
      const rawErr = await upstreamRes.text();
      try {
        const parsedErr = JSON.parse(rawErr) as { error?: { message?: string } };
        lastErrorDetail = sanitizeErrorDetail(parsedErr?.error?.message || rawErr);
      } catch {
        lastErrorDetail = sanitizeErrorDetail(rawErr);
      }
    } catch {
      lastErrorDetail = upstreamRes.statusText || "Upstream error";
    }

    const shouldFallback =
      upstreamRes.status === 404 ||
      (upstreamRes.status === 400 && /model/i.test(lastErrorDetail));
    if (!shouldFallback || i === modelCandidates.length - 1) {
      return jsonReply(
        {
          error: `OpenAI Realtime token error (HTTP ${upstreamRes.status}): ${lastErrorDetail}`,
        },
        502,
        corsHeaders,
      );
    }
  }

  if (!upstreamRes || !upstreamRes.ok) {
    return jsonReply(
      { error: `OpenAI Realtime token error: ${lastErrorDetail || "Unavailable"}` },
      502,
      corsHeaders,
    );
  }

  let data: { value?: string; expires_at?: number };
  try {
    data = (await upstreamRes.json()) as { value?: string; expires_at?: number };
  } catch {
    return jsonReply({ error: "Invalid response from OpenAI Realtime service." }, 502, corsHeaders);
  }

  if (!data?.value || typeof data.value !== "string") {
    return jsonReply({ error: "OpenAI did not return a live session token." }, 502, corsHeaders);
  }

  return jsonReply(
    {
      clientSecret: data.value,
      expiresAt: typeof data.expires_at === "number" ? data.expires_at : null,
      model: usedModel,
      targetLanguage,
      voice,
      speed,
    },
    200,
    corsHeaders,
  );
}
