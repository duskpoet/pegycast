import { requireNativeModule, EventEmitter } from "expo-modules-core";

export interface NowPlayingInfo {
  title: string;
  artist: string;
  artwork: string;
  duration: number;
  position: number;
  isPlaying: boolean;
  /** Playing from network (not a downloaded file); Android holds a Wi-Fi lock while playing */
  streaming: boolean;
}

interface MediaSessionNativeModule {
  updateNowPlaying(info: NowPlayingInfo): void;
  updatePlaybackState(isPlaying: boolean, position: number): void;
  clearNowPlaying(): void;
  addListener(eventName: string): void;
  removeListeners(count: number): void;
  // Android only: persistent debug log shared with native code
  appendLog?(source: string, message: string): void;
  getLog?(): string;
  clearLog?(): void;
  logDiagnostics?(): void;
}

let nativeModule: MediaSessionNativeModule | null = null;

try {
  nativeModule = requireNativeModule("MediaSession");
} catch {
  console.warn("MediaSession native module not available");
}

const emitter = nativeModule
  ? new EventEmitter(nativeModule as any)
  : null;

export function updateNowPlaying(info: NowPlayingInfo) {
  nativeModule?.updateNowPlaying(info);
}

export function updatePlaybackState(isPlaying: boolean, position: number) {
  nativeModule?.updatePlaybackState(isPlaying, position);
}

export function clearNowPlaying() {
  nativeModule?.clearNowPlaying();
}

export function addListener(
  _eventName: "onMediaCommand",
  listener: (event: { command: string; seekTime?: number }) => void
) {
  return emitter?.addListener("onMediaCommand", listener) ?? null;
}

/** True when the native side keeps the debug log (Android). */
export function hasNativeLog() {
  return typeof nativeModule?.appendLog === "function";
}

export function appendLog(source: string, message: string) {
  nativeModule?.appendLog?.(source, message);
}

export function getLog(): string {
  return nativeModule?.getLog?.() ?? "";
}

export function clearLog() {
  nativeModule?.clearLog?.();
}

export function logDiagnostics() {
  nativeModule?.logDiagnostics?.();
}
