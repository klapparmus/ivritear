export interface AudioInputOption {
  deviceId: string;
  label: string;
  isBluetooth: boolean;
}

const BLUETOOTH_MIC_RE =
  /\b(bluetooth|hands[- ]?free|headset|earbuds?|airpods?|galaxy buds|pixel buds|jabra|bose|sony wh|sony wf|sco|hfp)\b/i;

const BUILTIN_MIC_RE =
  /\b(built[- ]?in|internal|phone|bottom|speakerphone|microphone array|camcorder)\b/i;

export function isBluetoothMicLabel(label: string): boolean {
  return BLUETOOTH_MIC_RE.test(label);
}

/**
 * Picks the best microphone for ambient Hebrew room pickup on Android while keeping
 * connected Bluetooth headsets on clean A2DP output whenever possible.
 */
export function selectPreferredRoomMic(
  devices: AudioInputOption[],
): AudioInputOption | null {
  if (devices.length === 0) return null;

  const builtIn = devices.find((d) => !d.isBluetooth && BUILTIN_MIC_RE.test(d.label));
  if (builtIn) return builtIn;

  const nonBluetoothSpecific = devices.find(
    (d) => !d.isBluetooth && d.deviceId !== "default" && d.deviceId !== "communications",
  );
  if (nonBluetoothSpecific) return nonBluetoothSpecific;

  const anyNonBluetooth = devices.find((d) => !d.isBluetooth);
  if (anyNonBluetooth) return anyNonBluetooth;

  return devices[0];
}

export async function listAudioInputs(): Promise<AudioInputOption[]> {
  if (!navigator.mediaDevices?.enumerateDevices) return [];
  const all = await navigator.mediaDevices.enumerateDevices();
  const inputs = all.filter((d) => d.kind === "audioinput");
  return inputs.map((d, index) => {
    const label = d.label?.trim() || `Microphone ${index + 1}`;
    return {
      deviceId: d.deviceId,
      label,
      isBluetooth: isBluetoothMicLabel(label),
    };
  });
}

export async function acquireMicrophoneStream(
  deviceId?: string | null,
): Promise<MediaStream> {
  if (!navigator.mediaDevices?.getUserMedia) {
    throw new Error("Microphone access is not supported in this browser.");
  }

  const audioConstraints: MediaTrackConstraints = {
    echoCancellation: true,
    noiseSuppression: true,
    autoGainControl: true,
    channelCount: 1,
  };

  if (deviceId && deviceId !== "auto") {
    audioConstraints.deviceId = { ideal: deviceId };
  }

  return navigator.mediaDevices.getUserMedia({ audio: audioConstraints, video: false });
}

export interface MicLevelHandle {
  stop: () => void;
}

/**
 * Computes a lightweight 0..1 microphone RMS level for visual activity feedback
 * without altering the WebRTC audio track or Bluetooth output path.
 */
export function startMicLevelMonitor(
  stream: MediaStream,
  onLevel: (level: number) => void,
): MicLevelHandle {
  const AudioCtx =
    window.AudioContext ||
    (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
  if (!AudioCtx) {
    return { stop: () => {} };
  }

  let stopped = false;
  let rafId = 0;
  let ctx: AudioContext | null = null;

  try {
    ctx = new AudioCtx();
    const source = ctx.createMediaStreamSource(stream);
    const analyser = ctx.createAnalyser();
    analyser.fftSize = 256;
    analyser.smoothingTimeConstant = 0.72;
    source.connect(analyser);

    const samples = new Uint8Array(analyser.fftSize);
    const tick = () => {
      if (stopped) return;
      analyser.getByteTimeDomainData(samples);
      let sumSquares = 0;
      for (let i = 0; i < samples.length; i += 1) {
        const centered = (samples[i] - 128) / 128;
        sumSquares += centered * centered;
      }
      const rms = Math.sqrt(sumSquares / samples.length);
      const normalized = Math.min(1, rms * 3.4);
      onLevel(normalized);
      rafId = window.requestAnimationFrame(tick);
    };
    rafId = window.requestAnimationFrame(tick);
  } catch {
    return { stop: () => {} };
  }

  return {
    stop: () => {
      stopped = true;
      if (rafId) window.cancelAnimationFrame(rafId);
      if (ctx && ctx.state !== "closed") {
        void ctx.close().catch(() => {});
      }
    },
  };
}
