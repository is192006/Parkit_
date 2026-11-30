/**
 * QR reading for the arrival desk, entirely in the browser with the vendored jsQR
 * (/vendor/jsqr, Apache-2.0; loaded as window.jsQR). The QR code holds only the
 * opaque booking reference, so the decoded text is passed straight to verification.
 *
 * Camera access needs a secure context (HTTPS or localhost) and the user's permission;
 * photo upload works everywhere (on tablets, capture="environment" opens the camera app).
 */

const SCAN_INTERVAL_MS = 120;
// jsQR reads best at moderate resolutions: on large, softly focused images its binarizer misses
// codes it reads easily at ~640 px. Live frames alternate between two sizes; a photo is tried at
// several sizes, smallest first (fast), larger next (a small code in a big photo).
const FRAME_SIDES = [640, 960];
const PHOTO_SIDES = [640, 1024, 1600];

function decoder() {
  if (typeof window.jsQR !== 'function') throw new Error('The QR decoder did not load.');
  return window.jsQR;
}

/** Decodes the QR code in a canvas region; returns the text or null. */
function decodeCanvas(ctx, width, height, inversionAttempts) {
  const { data } = ctx.getImageData(0, 0, width, height);
  const hit = decoder()(data, width, height, { inversionAttempts });
  return hit && hit.data ? hit.data.trim() : null;
}

/**
 * A ParkIt QR code holds only an opaque booking reference (URL-safe letters, digits, '-' and '_').
 * Anything else (a URL, text, another system's code) is refused before it reaches the API.
 */
export function isBookingReference(text) {
  return typeof text === 'string' && /^[A-Za-z0-9_-]{1,64}$/.test(text);
}

/** True when the browser can offer live camera scanning here. */
export function cameraSupported() {
  return Boolean(window.isSecureContext && navigator.mediaDevices?.getUserMedia);
}

/** Friendly text for getUserMedia failures. */
export function cameraErrorMessage(err) {
  switch (err?.name) {
    case 'NotAllowedError': case 'SecurityError':
      return 'Camera permission was denied. Allow camera access, or upload a photo or type the reference.';
    case 'NotFoundError': case 'OverconstrainedError':
      return 'No camera was found. Upload a photo or type the reference.';
    case 'NotReadableError':
      return 'The camera is in use by another app. Close it, or upload a photo or type the reference.';
    default:
      return 'The camera could not be started. Upload a photo or type the reference.';
  }
}

/**
 * Starts scanning from the camera into `video`. Calls onResult(text) once, then stops.
 * Returns { stop } to cancel. Rejects when the camera cannot be opened.
 */
export async function startCameraScan(video, onResult) {
  if (!cameraSupported()) {
    const err = new Error('Camera scanning needs HTTPS (or localhost).');
    err.name = 'SecurityError';
    throw err;
  }
  decoder(); // fail fast if the library is missing
  const stream = await navigator.mediaDevices.getUserMedia({
    video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 }, height: { ideal: 720 } }, audio: false,
  });
  video.srcObject = stream;
  video.setAttribute('playsinline', '');
  video.muted = true;
  await video.play();

  const canvas = document.createElement('canvas');
  const ctx = canvas.getContext('2d', { willReadFrequently: true });
  let stopped = false;
  let timer = null;
  let frameNo = 0;

  const stop = () => {
    if (stopped) return;
    stopped = true;
    clearTimeout(timer);
    stream.getTracks().forEach((t) => t.stop());
    video.srcObject = null;
  };

  const tick = () => {
    if (stopped) return;
    const w = video.videoWidth;
    const h = video.videoHeight;
    if (w && h) {
      const scale = Math.min(1, FRAME_SIDES[frameNo++ % FRAME_SIDES.length] / Math.max(w, h));
      canvas.width = Math.round(w * scale);
      canvas.height = Math.round(h * scale);
      ctx.drawImage(video, 0, 0, canvas.width, canvas.height);
      // Live frames: one fast pass per frame; the next frame is another chance.
      const text = decodeCanvas(ctx, canvas.width, canvas.height, 'dontInvert');
      if (text) {
        stop();
        onResult(text);
        return;
      }
    }
    timer = setTimeout(tick, SCAN_INTERVAL_MS);
  };
  tick();
  return { stop };
}

/** Decodes a QR code from an image file (photo). Resolves with the text or null. */
export async function decodeImageFile(file) {
  decoder();
  const bitmap = await createImageBitmap(file);
  try {
    const canvas = document.createElement('canvas');
    const ctx = canvas.getContext('2d', { willReadFrequently: true });
    const longest = Math.max(bitmap.width, bitmap.height);
    const tried = new Set();
    for (const side of PHOTO_SIDES) {
      const scale = Math.min(1, side / longest);
      const key = Math.round(longest * scale);
      if (tried.has(key)) continue; // a small photo is not scaled up
      tried.add(key);
      canvas.width = Math.max(1, Math.round(bitmap.width * scale));
      canvas.height = Math.max(1, Math.round(bitmap.height * scale));
      ctx.imageSmoothingQuality = 'high';
      ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
      // A single photo gets the thorough pass (normal and inverted).
      const text = decodeCanvas(ctx, canvas.width, canvas.height, 'attemptBoth');
      if (text) return text;
    }
    return null;
  } finally {
    bitmap.close?.();
  }
}
