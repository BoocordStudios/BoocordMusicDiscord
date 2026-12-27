package com.boocord.music.audio;

import com.boocord.music.model.RepeatMode;
import com.boocord.music.model.Song;
import com.boocord.music.model.UserLanguage;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class GuildPlaybackState {
  private static final Logger LOGGER = Logger.getLogger(GuildPlaybackState.class.getName());
  private final String guildId;
  private final Object lock;
  private final Object persistenceLock = new Object();
  private final Map<String, Long> listeningRemainders = new HashMap<>();
  private final AudioPlayer audioPlayer;
  private final AudioPlayerSendHandler sendHandler;
  private final LinkedList<Song> queue;
  private final Set<String> failedSongs = new HashSet<>();
  private int priorityRequests;

  private volatile Song currentSong;
  private volatile Song pendingSong;
  private record TrackTiming(AudioTrack track, long endedAt) {}
  private final AtomicReference<TrackTiming> timing =
      new AtomicReference<>(new TrackTiming(null, Long.MAX_VALUE));
  private volatile boolean retired;
  private CompletableFuture<Void> events = CompletableFuture.completedFuture(null);
  private volatile String voiceChannelId;
  private boolean voiceConnectionRequested;
  private volatile String textChannelId;
  private volatile String controlMessageId;
  private volatile boolean shuffleMode;
  private volatile RepeatMode repeatMode;
  private volatile UserLanguage language;
  private volatile long lastActivity;
  private long loadVersion;
  private volatile ScheduledFuture<?> idleDisconnectFuture;

  public GuildPlaybackState(String guildId, AudioPlayer audioPlayer) {
    this.guildId = guildId;
    this.lock = new Object();
    this.audioPlayer = audioPlayer;
    this.sendHandler = new AudioPlayerSendHandler(audioPlayer);
    this.queue = new LinkedList<>();
    this.repeatMode = RepeatMode.OFF;
    this.language = UserLanguage.GERMAN;
    this.lastActivity = System.currentTimeMillis();
  }

  public String guildId() {
    return guildId;
  }

  public Object lock() {
    return lock;
  }

  Object persistenceLock() {
    return persistenceLock;
  }

  public AudioPlayer audioPlayer() {
    return audioPlayer;
  }

  public AudioPlayerSendHandler sendHandler() {
    return sendHandler;
  }

  public List<Song> queue() {
    return List.copyOf(queue);
  }

  int queueSize() {
    return queue.size();
  }

  void enqueue(Song song, boolean automatic) {
    queue.addLast(song.withAutomatic(automatic));
  }

  // Requests received while loading must precede the catalog in arrival order.
  void enqueuePriority(Song song) {
    queue.add(priorityRequests, song.withAutomatic(false));
    priorityRequests++;
  }

  Song pollNext() {
    if (priorityRequests > 0) {
      priorityRequests--;
    }
    return queue.pollFirst();
  }

  void clearQueue() {
    priorityRequests = 0;
    queue.clear();
  }

  private static String songKey(Song song) {
    return song.id() == null ? song.streamUrl() : "id:" + song.id();
  }

  void recordFailure(Song song) {
    failedSongs.add(songKey(song));
  }

  boolean canRefill(Song song) {
    return !failedSongs.contains(songKey(song));
  }

  public Song currentSong() {
    return currentSong;
  }

  public Song pendingSong() {
    return pendingSong;
  }

  public boolean retired() {
    return retired;
  }

  // Lavaplayer dispatches callbacks under its own player lock. Never acquire
  // the playback lock there, even when a callback is delivered synchronously.
  synchronized void dispatch(Executor executor, Runnable action) {
    if (!retired) {
      events = events.thenRunAsync(action, executor).exceptionally(error -> {
        LOGGER.log(Level.WARNING, "Playback event failed for guild " + guildId, error);
        return null;
      });
    }
  }

  // All playback transitions below are guarded by lock().
  boolean hasAutomaticLoad() {
    return pendingSong != null && pendingSong.automatic();
  }

  long beginLoad(Song song) {
    clearPlayback();
    pendingSong = song;
    return loadVersion;
  }

  void activate(AudioTrack track) {
    timing.set(new TrackTiming(track, Long.MAX_VALUE));
    currentSong = pendingSong;
    pendingSong = null;
  }

  AudioTrack currentTrack() {
    return timing.get().track();
  }

  // Lavaplayer holds its own lock here. Timestamp the first terminal event without
  // waiting for Discord edits or acquiring the guild lock.
  void recordTrackEnd(AudioTrack track) {
    TrackTiming active = timing.get();
    if (active.track() == track && active.endedAt() == Long.MAX_VALUE) {
      timing.compareAndSet(active, new TrackTiming(track, System.currentTimeMillis()));
    }
  }

  long listeningUntil(long now) {
    return Math.min(now, timing.get().endedAt());
  }

  // The database stores whole seconds. Keep fractions across pauses and track changes.
  long accountListeningMillis(String userId, long elapsedMillis) {
    synchronized (listeningRemainders) {
      long total = listeningRemainders.getOrDefault(userId, 0L) + Math.max(0L, elapsedMillis);
      listeningRemainders.put(userId, total % 1000);
      return total / 1000;
    }
  }

  long listeningRemainder(String userId) {
    synchronized (listeningRemainders) {
      return listeningRemainders.getOrDefault(userId, 0L);
    }
  }

  void clearPlayback() {
    loadVersion++;
    pendingSong = null;
    currentSong = null;
    timing.updateAndGet(previous -> new TrackTiming(null, previous.endedAt()));
  }

  void retire() {
    retired = true;
    clearPlayback();
    clearQueue();
  }

  public String voiceChannelId() {
    return voiceChannelId;
  }

  public void setVoiceChannelId(String voiceChannelId) {
    this.voiceChannelId = voiceChannelId;
  }

  boolean voiceConnectionRequested() {
    return voiceConnectionRequested;
  }

  void markVoiceConnectionRequested() {
    voiceConnectionRequested = true;
  }

  public String textChannelId() {
    return textChannelId;
  }

  public void setTextChannelId(String textChannelId) {
    this.textChannelId = textChannelId;
  }

  public String controlMessageId() {
    return controlMessageId;
  }

  public void setControlMessageId(String controlMessageId) {
    this.controlMessageId = controlMessageId;
  }

  public boolean shuffleMode() {
    return shuffleMode;
  }

  public void setShuffleMode(boolean shuffleMode) {
    this.shuffleMode = shuffleMode;
  }

  public RepeatMode repeatMode() {
    return repeatMode;
  }

  public void setRepeatMode(RepeatMode repeatMode) {
    this.repeatMode = repeatMode;
  }

  public UserLanguage language() {
    return language;
  }

  public void setLanguage(UserLanguage language) {
    this.language = language == null ? UserLanguage.GERMAN : language;
  }

  public long lastActivity() {
    return lastActivity;
  }

  public void touch() {
    this.lastActivity = System.currentTimeMillis();
  }

  long loadVersion() {
    return loadVersion;
  }

  public ScheduledFuture<?> idleDisconnectFuture() {
    return idleDisconnectFuture;
  }

  public void setIdleDisconnectFuture(ScheduledFuture<?> idleDisconnectFuture) {
    this.idleDisconnectFuture = idleDisconnectFuture;
  }
}
