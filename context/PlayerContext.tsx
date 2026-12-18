import AsyncStorage from "@react-native-async-storage/async-storage";
import { Audio, AVPlaybackStatus, AVPlaybackStatusSuccess } from "expo-av";
import {
  createContext,
  ReactNode,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { AppState } from "react-native";

import { debugLog } from "@/utils/debugLog";
import * as MediaSession from "../modules/media-session/src";
import { Episode, usePodcasts } from "./PodcastContext";

const STORAGE_KEY = "player_state";
const POSITIONS_KEY = "episode_positions";
const MAX_SAVED_POSITIONS = 500;

interface PlayerContextValue {
  currentEpisode: Episode | null;
  isPlaying: boolean;
  position: number;
  duration: number;
  playEpisode: (episode: Episode) => Promise<void>;
  togglePlayPause: () => Promise<void>;
  seek: (position: number) => Promise<void>;
  skipForward: () => Promise<void>;
  skipBackward: () => Promise<void>;
  stop: () => Promise<void>;
}

const PlayerContext = createContext<PlayerContextValue | null>(null);

// expo-av reports isPlaying=false while rebuffering; count that as playing so the
// UI doesn't flicker and the native wake/Wi-Fi locks aren't released mid-rebuffer
function isActivelyPlaying(status: AVPlaybackStatusSuccess) {
  return status.isPlaying || (status.shouldPlay && status.isBuffering);
}

export function PlayerProvider({ children }: { children: ReactNode }) {
  const { updateEpisode } = usePodcasts();
  const soundRef = useRef<Audio.Sound | null>(null);
  const [currentEpisode, setCurrentEpisode] = useState<Episode | null>(null);
  const [isPlaying, setIsPlaying] = useState(false);
  const [position, setPosition] = useState(0);
  const [duration, setDuration] = useState(0);
  const positionRef = useRef(0);
  const episodeRef = useRef<Episode | null>(null);
  const isPlayingRef = useRef(false);
  const durationRef = useRef(0);
  const markedListenedRef = useRef<string | null>(null);
  const positionsRef = useRef<Record<string, { pos: number; ts: number }>>({});
  const lastStatusKeyRef = useRef<string | null>(null);

  useEffect(() => {
    const sub = AppState.addEventListener("change", (state) => {
      debugLog("player", `app state -> ${state} isPlaying=${isPlayingRef.current}`);
    });
    return () => sub.remove();
  }, []);

  const persistState = useCallback(() => {
    const ep = episodeRef.current;
    const pos = positionRef.current;
    if (!ep) return;
    positionsRef.current[ep.id] = { pos, ts: Date.now() };
    // Prune least-recently-used entries
    const keys = Object.keys(positionsRef.current);
    if (keys.length > MAX_SAVED_POSITIONS) {
      keys.sort((a, b) => positionsRef.current[a].ts - positionsRef.current[b].ts);
      for (let i = 0; i < keys.length - MAX_SAVED_POSITIONS; i++) {
        delete positionsRef.current[keys[i]];
      }
    }
    AsyncStorage.multiSet([
      [STORAGE_KEY, JSON.stringify({ episode: ep, position: pos })],
      [POSITIONS_KEY, JSON.stringify(positionsRef.current)],
    ]).catch(console.error);
  }, []);

  useEffect(() => {
    positionRef.current = position;
  }, [position]);

  useEffect(() => {
    episodeRef.current = currentEpisode;
  }, [currentEpisode]);

  useEffect(() => {
    isPlayingRef.current = isPlaying;
  }, [isPlaying]);

  useEffect(() => {
    durationRef.current = duration;
  }, [duration]);

  // Update media session playback state when playing/position changes
  useEffect(() => {
    if (currentEpisode) {
      MediaSession.updatePlaybackState(isPlaying, position);
    }
  }, [isPlaying, currentEpisode, Math.floor(position / 5)]); // Update every ~5 seconds

  // Save playback state periodically
  useEffect(() => {
    const interval = setInterval(persistState, 5000);
    return () => clearInterval(interval);
  }, []);

  // Listen for media session commands (headphones, notification, lock screen)
  useEffect(() => {
    const subscription = MediaSession.addListener(
      "onMediaCommand",
      (event: { command: string; seekTime?: number }) => {
        debugLog("player", `media command ${event.command}${event.seekTime != null ? ` ${event.seekTime}s` : ""}`);
        switch (event.command) {
          case "play":
            soundRef.current?.playAsync();
            break;
          case "pause":
            soundRef.current?.pauseAsync();
            break;
          case "togglePlayPause":
            if (isPlayingRef.current) {
              soundRef.current?.pauseAsync();
            } else {
              soundRef.current?.playAsync();
            }
            break;
          case "stop":
            stopPlayback();
            break;
          case "skipForward":
            handleSkipForward();
            break;
          case "skipBackward":
            handleSkipBackward();
            break;
          case "seek":
            if (event.seekTime != null) {
              soundRef.current?.setPositionAsync(event.seekTime * 1000);
              setPosition(event.seekTime);
            }
            break;
        }
      }
    );
    return () => subscription?.remove();
  }, []);

  useEffect(() => {
    Audio.setAudioModeAsync({
      allowsRecordingIOS: false,
      staysActiveInBackground: true,
      playsInSilentModeIOS: true,
      shouldDuckAndroid: true,
    }).catch(console.error);

    // Load positions first, then restore playback state using them
    AsyncStorage.multiGet([POSITIONS_KEY, STORAGE_KEY])
      .then(([[, posRaw], [, stateRaw]]) => {
        if (posRaw) {
          try { positionsRef.current = JSON.parse(posRaw); } catch (e) { console.error("Failed to parse positions", e); }
        }
        if (!stateRaw) return;
        let episode: Episode, savedPos: number;
        try {
          ({ episode, position: savedPos } = JSON.parse(stateRaw));
        } catch (e) { console.error("Failed to parse player state", e); return; }
        if (!episode) return;
        // Use positions map as source of truth over stale STORAGE_KEY
        savedPos = positionsRef.current[episode.id]?.pos ?? savedPos;
        debugLog("player", `restoring "${episode.title}" at ${Math.round(savedPos)}s (paused)`);
        setCurrentEpisode(episode);
        setPosition(savedPos);
        const uri = episode.downloadedPath || episode.audioUrl;
        Audio.Sound.createAsync(
          { uri },
          { shouldPlay: false, positionMillis: savedPos * 1000 },
          onPlaybackStatusUpdate
        ).then(({ sound }) => {
          soundRef.current = sound;
          MediaSession.updateNowPlaying({
            title: episode.title,
            artist: "Podcast",
            artwork: episode.imageUrl,
            duration: episode.duration || 0,
            position: savedPos,
            isPlaying: false,
            streaming: !episode.downloadedPath,
          });
        }).catch(console.error);
      })
      .catch(console.error);

    return () => {
      persistState();
      soundRef.current?.unloadAsync().catch(console.error);
      MediaSession.clearNowPlaying();
    };
  }, []);

  const onPlaybackStatusUpdate = useCallback((status: AVPlaybackStatus) => {
    if (!status.isLoaded) {
      const key = `unloaded:${status.error ?? ""}`;
      if (lastStatusKeyRef.current !== key) {
        lastStatusKeyRef.current = key;
        debugLog("player", `status not loaded${status.error ? ` error=${status.error}` : ""}`);
      }
      setIsPlaying(false);
      return;
    }
    // Log only transitions; isPlaying=false with shouldPlay=true and not buffering
    // means something outside our code paused the player (e.g. audio focus loss)
    const key = `playing=${status.isPlaying} shouldPlay=${status.shouldPlay} buffering=${status.isBuffering}`;
    if (lastStatusKeyRef.current !== key || status.didJustFinish) {
      lastStatusKeyRef.current = key;
      const playable = status.playableDurationMillis != null ? ` playable=${Math.round(status.playableDurationMillis / 1000)}s` : "";
      debugLog(
        "player",
        `status ${key} pos=${Math.round(status.positionMillis / 1000)}s${playable}${status.didJustFinish ? " didJustFinish" : ""}`
      );
    }
    setIsPlaying(isActivelyPlaying(status));
    setPosition(status.positionMillis / 1000);
    setDuration((status.durationMillis ?? 0) / 1000);
    const ep = episodeRef.current;
    if (ep && markedListenedRef.current !== ep.id) {
      const dur = status.durationMillis ?? 0;
      if (status.didJustFinish || (dur > 0 && status.positionMillis / dur >= 0.9)) {
        markedListenedRef.current = ep.id;
        updateEpisode(ep.id, { listenedAt: Date.now() });
        delete positionsRef.current[ep.id];
      }
    }
  }, [updateEpisode]);

  const playEpisode = useCallback(
    async (episode: Episode) => {
      // Save outgoing episode position
      const prevEp = episodeRef.current;
      const prevPos = positionRef.current;
      if (prevEp) {
        positionsRef.current[prevEp.id] = { pos: prevPos, ts: Date.now() };
      }

      if (soundRef.current) {
        await soundRef.current.unloadAsync();
        soundRef.current = null;
      }

      const savedPos = positionsRef.current[episode.id]?.pos ?? 0;
      debugLog(
        "player",
        `playEpisode "${episode.title}" from ${Math.round(savedPos)}s ${episode.downloadedPath ? "(downloaded)" : "(streaming)"}`
      );
      setCurrentEpisode(episode);
      setPosition(savedPos);
      setDuration(0);
      markedListenedRef.current = null;

      const uri = episode.downloadedPath || episode.audioUrl;
      const { sound } = await Audio.Sound.createAsync(
        { uri },
        { shouldPlay: true, positionMillis: savedPos * 1000 },
        onPlaybackStatusUpdate
      );
      soundRef.current = sound;

      // Update media session now playing info
      MediaSession.updateNowPlaying({
        title: episode.title,
        artist: "Podcast",
        artwork: episode.imageUrl,
        duration: episode.duration || 0,
        position: savedPos,
        isPlaying: true,
        streaming: !episode.downloadedPath,
      });

      // Persist outgoing position saved above (episodeRef still points to prevEp)
      AsyncStorage.setItem(
        POSITIONS_KEY,
        JSON.stringify(positionsRef.current)
      ).catch(console.error);
    },
    [onPlaybackStatusUpdate]
  );

  const togglePlayPause = useCallback(async () => {
    if (!soundRef.current) return;
    try {
      const status = await soundRef.current.getStatusAsync();
      if (!status.isLoaded) return;
      const pausing = isActivelyPlaying(status);
      debugLog("player", `togglePlayPause (UI) -> ${pausing ? "pause" : "play"}`);
      if (pausing) {
        await soundRef.current.pauseAsync();
      } else {
        await soundRef.current.playAsync();
      }
    } catch (e) {
      console.error("togglePlayPause failed", e);
    }
  }, []);

  const seek = useCallback(async (positionSecs: number) => {
    if (!soundRef.current) return;
    try {
      await soundRef.current.setPositionAsync(positionSecs * 1000);
      setPosition(positionSecs);
    } catch (e) {
      console.error("seek failed", e);
    }
  }, []);

  const handleSkipForward = useCallback(async () => {
    if (!soundRef.current) return;
    try {
      const status = await soundRef.current.getStatusAsync();
      if (!status.isLoaded) return;
      const newPos = Math.min(
        (status.positionMillis + 30000) / 1000,
        durationRef.current
      );
      await soundRef.current.setPositionAsync(newPos * 1000);
      setPosition(newPos);
    } catch (e) {
      console.error("skipForward failed", e);
    }
  }, []);

  const handleSkipBackward = useCallback(async () => {
    if (!soundRef.current) return;
    try {
      const status = await soundRef.current.getStatusAsync();
      if (!status.isLoaded) return;
      const newPos = Math.max((status.positionMillis - 15000) / 1000, 0);
      await soundRef.current.setPositionAsync(newPos * 1000);
      setPosition(newPos);
    } catch (e) {
      console.error("skipBackward failed", e);
    }
  }, []);

  const stopPlayback = useCallback(async () => {
    debugLog("player", "stopPlayback");
    // Save position to positions map (STORAGE_KEY is removed below since playback is stopping)
    const ep = episodeRef.current;
    if (ep) {
      positionsRef.current[ep.id] = { pos: positionRef.current, ts: Date.now() };
      AsyncStorage.setItem(
        POSITIONS_KEY,
        JSON.stringify(positionsRef.current)
      ).catch(console.error);
    }

    if (soundRef.current) {
      try {
        await soundRef.current.unloadAsync();
      } catch (e) {
        console.error("stopPlayback unload failed", e);
      }
      soundRef.current = null;
    }
    setCurrentEpisode(null);
    setIsPlaying(false);
    setPosition(0);
    setDuration(0);
    MediaSession.clearNowPlaying();
    AsyncStorage.removeItem(STORAGE_KEY).catch(console.error);
  }, []);

  const value = useMemo(
    () => ({
      currentEpisode,
      isPlaying,
      position,
      duration,
      playEpisode,
      togglePlayPause,
      seek,
      skipForward: handleSkipForward,
      skipBackward: handleSkipBackward,
      stop: stopPlayback,
    }),
    [
      currentEpisode,
      isPlaying,
      position,
      duration,
      playEpisode,
      togglePlayPause,
      seek,
      handleSkipForward,
      handleSkipBackward,
      stopPlayback,
    ]
  );

  return <PlayerContext.Provider value={value}>{children}</PlayerContext.Provider>;
}

export function usePlayer() {
  const ctx = useContext(PlayerContext);
  if (!ctx) throw new Error("usePlayer must be used within PlayerProvider");
  return ctx;
}
