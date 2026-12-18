import AsyncStorage from "@react-native-async-storage/async-storage";
import Constants from "expo-constants";
import { Platform, Share } from "react-native";

import * as MediaSession from "@/modules/media-session/src";

// Persistent debug log for diagnosing playback issues on a real device.
// On Android lines go to a native file (shared with the media-session module, written
// synchronously, survives process death). Elsewhere they go to a ring buffer in AsyncStorage.

const FALLBACK_KEY = "debug_log";
const FALLBACK_MAX_LINES = 3000;
// Android caps Binder transactions at ~1 MB and strings travel as UTF-16; keep well under it
const MAX_EXPORT_CHARS = 150_000;

let fallbackLines: string[] = [];
let fallbackLoad: Promise<void> | null = null;
let persistTimer: ReturnType<typeof setTimeout> | null = null;

function stringify(arg: unknown): string {
  if (typeof arg === "string") return arg;
  if (arg instanceof Error) return `${arg.name}: ${arg.message}${arg.stack ? `\n${arg.stack}` : ""}`;
  try {
    return JSON.stringify(arg);
  } catch {
    return String(arg);
  }
}

// Merge the previous session's lines in front of anything logged since startup, once;
// writes wait for this so they never overwrite the stored log with only the new lines
function loadFallback(): Promise<void> {
  fallbackLoad ??= AsyncStorage.getItem(FALLBACK_KEY)
    .then((raw) => {
      if (raw) fallbackLines = [...raw.split("\n"), ...fallbackLines].slice(-FALLBACK_MAX_LINES);
    })
    .catch(() => {});
  return fallbackLoad;
}

function persistFallbackSoon() {
  if (persistTimer) return;
  persistTimer = setTimeout(() => {
    loadFallback().then(() => {
      persistTimer = null;
      AsyncStorage.setItem(FALLBACK_KEY, fallbackLines.join("\n")).catch(() => {});
    });
  }, 2000);
}

export function debugLog(source: string, ...args: unknown[]) {
  const message = args.map(stringify).join(" ");
  if (MediaSession.hasNativeLog()) {
    try {
      MediaSession.appendLog(source, message);
    } catch {
      // never let logging break the app
    }
    return;
  }
  fallbackLines.push(`${new Date().toISOString()} [${source}] ${message}`);
  if (fallbackLines.length > FALLBACK_MAX_LINES) {
    fallbackLines = fallbackLines.slice(-FALLBACK_MAX_LINES);
  }
  persistFallbackSoon();
}

let installed = false;

/** Mirror console.warn/error and uncaught JS errors into the debug log. Call once at startup. */
export function installDebugLog() {
  if (installed) return;
  installed = true;

  if (!MediaSession.hasNativeLog()) loadFallback();

  const origWarn = console.warn;
  const origError = console.error;
  console.warn = (...args: unknown[]) => {
    debugLog("console.warn", ...args);
    origWarn(...args);
  };
  console.error = (...args: unknown[]) => {
    debugLog("console.error", ...args);
    origError(...args);
  };

  const errorUtils = (global as any).ErrorUtils;
  if (errorUtils?.getGlobalHandler) {
    const prev = errorUtils.getGlobalHandler();
    errorUtils.setGlobalHandler((error: unknown, isFatal?: boolean) => {
      debugLog("js", `uncaught ${isFatal ? "fatal " : ""}error:`, error);
      prev?.(error, isFatal);
    });
  }

  debugLog(
    "js",
    `app start version=${Constants.expoConfig?.version ?? "?"} platform=${Platform.OS} os=${Platform.Version}`
  );
}

export async function getDebugLogText(): Promise<string> {
  MediaSession.logDiagnostics();
  let text: string;
  if (MediaSession.hasNativeLog()) {
    text = MediaSession.getLog();
  } else {
    await loadFallback();
    text = fallbackLines.join("\n");
  }
  if (text.length > MAX_EXPORT_CHARS) {
    text = "…(truncated)\n" + text.slice(text.length - MAX_EXPORT_CHARS);
  }
  return text;
}

export async function shareDebugLog() {
  const text = await getDebugLogText();
  await Share.share({
    title: "Pegycast debug log",
    message: text || "(debug log is empty)",
  });
}

export function clearDebugLog() {
  MediaSession.clearLog();
  fallbackLines = [];
  fallbackLoad = Promise.resolve();
  AsyncStorage.removeItem(FALLBACK_KEY).catch(() => {});
}
