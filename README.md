# IvritEar — Live Hebrew-Only Voice Translator PWA

Installable Android Progressive Web App (PWA) for ultra-fast, in-sync Hebrew-to-English/Russian voice translation straight into your Bluetooth headset — while staying **100% silent** on English and Russian speech around you.

## How It Works
- **OpenAI Realtime GA over WebRTC**: Direct browser-to-OpenAI audio streaming (`POST /v1/realtime/calls`) authenticated by short-lived ephemeral keys minted server-side (`POST /api/realtime-token` → OpenAI `POST /v1/realtime/client_secrets`).
- **Deterministic Hebrew-Only Gate**: Configures `server_vad` with `create_response: false`, `far_field` room noise reduction, and snappy `280ms` phrase detection. Incoming turns are checked for Hebrew script (`U+05D0–U+05EA`): pure Russian and English turns are dropped and deleted without ever invoking `response.create`.
- **Android Bluetooth Room-Mic Priority**: Prefers the phone's built-in microphone to pick up Hebrew speakers around you while keeping connected Bluetooth headphones on clean playback.
- **Translation-Only Always-Awake Screen**: High-contrast dark charcoal UI with large translated text only (zero Hebrew clutter), automatic Screen Wake Lock, instant `EN | RU` switch, voice pace control, Mute Voice, Clear, and zero saved history.

## Development & Verification
```bash
npm install
npm run typecheck
npm test
npm run build
npm run test:e2e
```

## Cloudflare Workers Deployment
```bash
npx wrangler secret put OPENAI_API_KEY
npm run deploy
```
