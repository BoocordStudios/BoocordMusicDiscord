package com.boocord.music.audio;

import com.boocord.music.api.BoocordApiClient;
import com.boocord.music.config.BotConfig;
import com.boocord.music.db.DatabaseService;
import com.boocord.music.discord.ComponentFactory;
import com.boocord.music.model.PlaybackSession;
import com.boocord.music.model.RepeatMode;
import com.boocord.music.model.Song;
import com.boocord.music.model.UserLanguage;
import com.boocord.music.util.ShuffleUtils;
import com.boocord.music.util.StringSanitizer;
import com.boocord.music.util.UserFacingException;
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.player.event.AudioEventAdapter;
import com.sedmelluq.discord.lavaplayer.source.http.HttpAudioSourceManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackEndReason;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;

public final class PlaybackService {
  private static final Logger LOGGER = Logger.getLogger(PlaybackService.class.getName());

  private final JDA jda;
  private final BotConfig config;
  private final BoocordApiClient apiClient;
  private final DatabaseService databaseService;
  // Guarded by this. Lavaplayer starts periodic cleanup as soon as its manager is built.
  private AudioPlayerManager playerManager;
  private volatile boolean shuttingDown;
  private volatile String restoreSummary = "not attempted";
  private final Map<String, GuildPlaybackState> states;
  private final Map<String, RequestGroup> requests = new ConcurrentHashMap<>();
  private final Map<String, Long> activeListening;
  private final Map<String, ScheduledFuture<?>> persistTasks;
  private final ScheduledExecutorService scheduler;

  public PlaybackService(
      JDA jda,
      BotConfig config,
      BoocordApiClient apiClient,
      DatabaseService databaseService
  ) {
    this(jda, config, apiClient, databaseService, null);
  }

  PlaybackService(
      JDA jda,
      BotConfig config,
      BoocordApiClient apiClient,
      DatabaseService databaseService,
      AudioPlayerManager playerManager
  ) {
    this.jda = jda;
    this.config = config;
    this.apiClient = apiClient;
    this.databaseService = databaseService;
    this.playerManager = playerManager;
    this.states = new ConcurrentHashMap<>();
    this.activeListening = new ConcurrentHashMap<>();
    this.persistTasks = new ConcurrentHashMap<>();
    this.scheduler = Executors.newScheduledThreadPool(4);
  }

  public void restoreSessions() {
    List<PlaybackSession> sessions;
    try {
      sessions = databaseService.getPlaybackSessions();
    } catch (SQLException exception) {
      restoreSummary = "database read failed";
      LOGGER.log(Level.SEVERE, "Failed to read saved playback sessions.", exception);
      return;
    }

    int submitted = 0;
    int failed = 0;
    for (PlaybackSession session : sessions) {
      try {
        if (restoreSession(session)) {
          submitted++;
        }
      } catch (SQLException | RuntimeException exception) {
        failed++;
        LOGGER.log(Level.WARNING, "Failed to restore playback for guild " + session.guildId(), exception);
      }
    }
    restoreSummary = "saved=" + sessions.size() + " loadsRequested=" + submitted
        + " skipped=" + (sessions.size() - submitted - failed) + " errors=" + failed;
  }

  public String restoreSummary() {
    return restoreSummary;
  }

  private boolean restoreSession(PlaybackSession session) throws SQLException {
    Guild guild = jda.getGuildById(session.guildId());
    if (guild == null) {
      databaseService.deletePlaybackSession(session.guildId());
      return false;
    }

    AudioChannel voiceChannel = guild.getVoiceChannelById(session.voiceChannelId());
    GuildMessageChannel textChannel = jda.getChannelById(GuildMessageChannel.class, session.textChannelId());
    if (voiceChannel == null || textChannel == null) {
      databaseService.deletePlaybackSession(session.guildId());
      return false;
    }
    if (!canPlayIn(guild, voiceChannel)) {
      LOGGER.warning("Skipping saved session for guild " + guild.getId() + ", channel "
          + voiceChannel.getId() + ". Missing VOICE_CONNECT or VOICE_SPEAK permission.");
      return false;
    }

    List<Song> songs = new ArrayList<>();
    if (session.currentSong() != null) {
      songs.add(session.currentSong());
    }
    songs.addAll(session.queue());
    songs.removeIf(song -> apiClient.toSessionSong(song).streamUrl() == null);
    if (songs.isEmpty()) {
      LOGGER.warning("No playable songs in saved session for guild " + guild.getId());
      return false;
    }

    GuildPlaybackState state = getOrCreateState(guild);
    try {
      synchronized (state.lock()) {
        state.setShuffleMode(session.shuffleMode());
        state.setControlMessageId(session.controlMessageId());
        state.setRepeatMode(RepeatMode.fromDatabaseValue(session.repeatMode()));
        state.audioPlayer().setVolume(session.volume());
        state.audioPlayer().setPaused(session.paused());
        songs.subList(1, songs.size()).forEach(song -> state.enqueue(song, song.automatic()));
        connect(guild, state, voiceChannel, textChannel);
        startSong(guild, state, songs.get(0), false);
        return true;
      }
    } catch (RuntimeException exception) {
      states.remove(guild.getId(), state);
      retireState(state);
      disconnect(state);
      throw exception;
    }
  }

  public String playbackSummary() {
    int playing = 0, paused = 0, loading = 0, idle = 0;
    for (GuildPlaybackState state : states.values()) {
      if (state.retired()) {
        continue;
      }
      if (state.pendingSong() != null) {
        loading++;
      } else if (state.currentSong() == null) {
        idle++;
      } else if (state.audioPlayer().isPaused()) {
        paused++;
      } else {
        playing++;
      }
    }
    return "playing=" + playing + " paused=" + paused + " loading=" + loading + " idle=" + idle;
  }

  public void shutdown() {
    AudioPlayerManager manager;
    synchronized (this) {
      if (shuttingDown) {
        return;
      }
      shuttingDown = true;
      manager = playerManager;
    }
    Set<String> guildIds = Set.copyOf(states.keySet());
    for (String guildId : guildIds) {
      try {
        GuildPlaybackState state = states.get(guildId);
        if (state != null) {
          cancelPersist(guildId);
          persistState(state, true);
          disconnect(state);
        }
      } catch (Exception exception) {
        LOGGER.log(Level.WARNING, "Shutdown failed for guild " + guildId, exception);
      }
    }
    scheduler.shutdownNow();
    persistTasks.clear();
    if (manager != null) {
      manager.shutdown();
    }
  }

  public GuildPlaybackState getState(String guildId) {
    return states.get(guildId);
  }

  public Song getCurrentSong(String guildId) {
    GuildPlaybackState state = states.get(guildId);
    return state == null ? null : state.currentSong();
  }

  public QueueSnapshot getQueueSnapshot(String guildId) {
    GuildPlaybackState state = states.get(guildId);
    if (state == null) {
      return new QueueSnapshot(null, List.of());
    }

    synchronized (state.lock()) {
      return new QueueSnapshot(state.currentSong() != null ? state.currentSong() : state.pendingSong(),
          state.queue());
    }
  }

  public long getCurrentSessionSeconds(String guildId, String userId) {
    Long startedAt = activeListening.get(guildId + "-" + userId);
    if (startedAt == null) {
      return 0L;
    }
    GuildPlaybackState state = states.get(guildId);
    if (state == null) {
      return 0L;
    }
    long elapsed = Math.max(0L, state.listeningUntil(System.currentTimeMillis()) - startedAt);
    return (elapsed + state.listeningRemainder(userId)) / 1_000L;
  }

  private static boolean canPlayIn(Guild guild, AudioChannel channel) {
    return guild.getSelfMember().hasPermission(channel, Permission.VOICE_CONNECT, Permission.VOICE_SPEAK);
  }

  public String getVoiceAccessError(Member member, Guild guild, boolean requirePlayback) {
    return getVoiceAccessError(member, guild, requirePlayback, UserLanguage.GERMAN);
  }

  public String getVoiceAccessError(
      Member member,
      Guild guild,
      boolean requirePlayback,
      UserLanguage language
  ) {
    try {
      requireVoiceChannel(member, guild, requirePlayback);
      return null;
    } catch (UserFacingException error) {
      return error.getMessage(language);
    }
  }

  private AudioChannel requireVoiceChannel(Member member, Guild guild, boolean requirePlayback) {
    var voice = member == null ? null : member.getVoiceState();
    AudioChannel userChannel = voice == null || !voice.inAudioChannel() ? null : voice.getChannel();
    if (userChannel == null) {
      throw new UserFacingException("Du musst in einem Voice-Channel sein.", "You need to be in a voice channel.");
    }

    if (!requirePlayback && !canPlayIn(guild, userChannel)) {
      throw new UserFacingException(
          "Ich brauche in diesem Sprachkanal die Berechtigungen „Verbinden“ und „Sprechen“.",
          "I need the Connect and Speak permissions in this voice channel."
      );
    }

    GuildPlaybackState state = states.get(guild.getId());
    if (state == null || state.voiceChannelId() == null) {
      if (requirePlayback) {
        throw new UserFacingException("Aktuell läuft keine Wiedergabe.", "Nothing is currently playing.");
      }
      return userChannel;
    }

    AudioChannel connected = guild.getAudioManager().getConnectedChannel();
    if (!state.voiceChannelId().equals(userChannel.getId())
        || (connected != null && !connected.getId().equals(userChannel.getId()))) {
      throw new UserFacingException(
          "Du musst im gleichen Voice-Channel wie der Bot sein.",
          "You need to be in the same voice channel as the bot."
      );
    }

    return userChannel;
  }

  public void enqueueSong(
      Guild guild,
      Member member,
      GuildMessageChannel channel,
      Song song,
      boolean playImmediately
  ) {
    enqueueSong(guild, member, channel, song, playImmediately, UserLanguage.GERMAN);
  }

  public boolean enqueueSong(
      Guild guild,
      Member member,
      GuildMessageChannel channel,
      Song song,
      boolean playImmediately,
      UserLanguage language
  ) {
    return enqueueSong(guild, member, channel, song, playImmediately, language, null);
  }

  private boolean enqueueSong(
      Guild guild, Member member, GuildMessageChannel channel, Song song,
      boolean playImmediately, UserLanguage language, PlaybackRequest request
  ) {
    String expectedVoice = expectedVoiceChannel(member, guild, request);
    Song sanitized = apiClient.toSessionSong(song);
    GuildPlaybackState state = getOrCreateState(guild);
    boolean starting;
    synchronized (state.lock()) {
      requireActiveState(state);
      bindVoiceChannel(state, member, guild, expectedVoice);
      state.setLanguage(language);
      state.setTextChannelId(channel.getId());
      state.touch();
      // Another search may already have started a new song while this API request was in flight.
      boolean canInterrupt = playImmediately && (request == null || request.originalSong == state.currentSong());
      starting = state.pendingSong() == null && (canInterrupt || state.currentSong() == null);
      if (starting) {
        startSong(guild, state, sanitized, playImmediately);
      } else if (playImmediately) {
        state.enqueuePriority(sanitized);
      } else {
        state.enqueue(sanitized, false);
      }
      if (request != null) {
        request.recordMutation(false);
      }
    }
    schedulePersist(guild.getId());
    syncControlMessage(guild.getId());
    return starting;
  }

  public void replaceQueueWithSongs(
      Guild guild,
      Member member,
      GuildMessageChannel channel,
      List<Song> songs,
      boolean shuffle
  ) {
    replaceQueueWithSongs(guild, member, channel, songs, shuffle, UserLanguage.GERMAN);
  }

  public void replaceQueueWithSongs(
      Guild guild,
      Member member,
      GuildMessageChannel channel,
      List<Song> songs,
      boolean shuffle,
      UserLanguage language
  ) {
    replaceQueueWithSongs(guild, member, channel, songs, shuffle, language, null);
  }

  private void replaceQueueWithSongs(Guild guild, Member member, GuildMessageChannel channel,
      List<Song> songs, boolean shuffle, UserLanguage language, PlaybackRequest request) {
    String expectedVoice = expectedVoiceChannel(member, guild, request);
    List<Song> nextSongs = shuffle ? ShuffleUtils.shuffledCopy(songs) : new ArrayList<>(songs);
    GuildPlaybackState state = getOrCreateState(guild);
    synchronized (state.lock()) {
      requireActiveState(state);
      bindVoiceChannel(state, member, guild, expectedVoice);
      state.setLanguage(language);
      state.setTextChannelId(channel.getId());
      state.setShuffleMode(shuffle);
      state.touch();
      state.clearQueue();
      // Keep an explicit request, but invalidate a pending repeat or catalog load.
      if (!shuffle) {
        state.setRepeatMode(RepeatMode.OFF);
        if (state.hasAutomaticLoad()) {
          state.clearPlayback();
        }
        Song active = state.currentSong() != null ? state.currentSong() : state.pendingSong();
        if (active != null && active.id() != null) {
          nextSongs.removeIf(song -> song != null && active.id().equals(song.id()));
        }
      }
      nextSongs.stream().map(apiClient::toSessionSong).filter(Objects::nonNull)
          .forEach(song -> state.enqueue(song, shuffle));
      if (state.currentSong() == null && state.pendingSong() == null) {
        var next = state.pollNext();
        if (next != null) {
          startSong(guild, state, next, false);
        }
      }
      if (request != null) {
        request.recordMutation(true);
      }
    }
    schedulePersist(guild.getId());
    syncControlMessage(guild.getId());
  }

  private String expectedVoiceChannel(Member member, Guild guild, PlaybackRequest request) {
    String id = requireVoiceChannel(member, guild, false).getId();
    if (request != null && !id.equals(request.voiceId)) {
      throw channelChanged();
    }
    return id;
  }

  private void bindVoiceChannel(GuildPlaybackState state, Member member, Guild guild, String expected) {
    try {
      if (!expected.equals(requireVoiceChannel(member, guild, false).getId())) {
        throw channelChanged();
      }
      state.setVoiceChannelId(expected);
    } catch (UserFacingException error) {
      // A rejected first request must not leave a session with no channel behind.
      if (state.voiceChannelId() == null) {
        state.retire();
        states.remove(state.guildId(), state);
      }
      throw error;
    }
  }

  private static UserFacingException channelChanged() {
    return new UserFacingException("Der Sprachkanal hat sich geändert.", "The voice channel has changed.");
  }

  public boolean togglePause(String guildId) {
    return changePause(guildId, null);
  }

  public void setPaused(String guildId, boolean paused) {
    changePause(guildId, paused);
  }

  private boolean changePause(String guildId, Boolean requestedPause) {
    GuildPlaybackState state = requireStateWithPlayback(guildId);
    boolean paused;
    synchronized (state.lock()) {
      requireActiveState(state);
      boolean wasPaused = state.audioPlayer().isPaused();
      paused = requestedPause == null ? !wasPaused : requestedPause;
      if (paused == wasPaused) {
        return paused;
      }
      state.audioPlayer().setPaused(paused);
      if (paused) {
        flushListeningStats(guildId);
      } else {
        initializeActiveListeners(guildId);
      }
    }

    syncControlMessage(guildId);
    schedulePersist(guildId);
    return paused;
  }

  public void skip(String guildId) {
    GuildPlaybackState state = requireStateWithPlayback(guildId);
    Guild guild = jda.getGuildById(guildId);
    boolean idle;
    synchronized (state.lock()) {
      requireActiveState(state);
      flushListeningStats(guildId);
      state.clearPlayback();
      state.audioPlayer().stopTrack();
      var next = state.pollNext();
      idle = guild == null || next == null;
      if (idle) {
        scheduleIdleDisconnect(state);
      } else {
        startSong(guild, state, next, false);
      }
    }
    if (idle) {
      disableControlMessage(guildId);
    }
    schedulePersist(guildId);
  }

  // Register before Discord acknowledgement. Only the final queue mutation shares
  // a monitor with stop, so slow lookups do not block cancellation or the gateway.
  public PlaybackRequest beginRequest(String guildId, Member member) {
    return new PlaybackRequest(guildId, member, voiceId(member));
  }

  public Supplier<PlaybackRequest> prepareRequest(String guildId, Member member) {
    String originalVoice = voiceId(member);
    return () -> new PlaybackRequest(guildId, member, originalVoice);
  }

  private static String voiceId(Member member) {
    var voice = member == null ? null : member.getVoiceState();
    var channel = voice == null ? null : voice.getChannel();
    return channel == null ? null : channel.getId();
  }

  private static final class RequestGroup {
    final Set<PlaybackRequest> active = ConcurrentHashMap.newKeySet();
    long nextOrder; // Assigned inside requests.compute, before Discord acknowledges the command.
    long latestMutation; // Guarded by the group monitor, retained until the last request closes.
    long latestReplacement;
  }

  public final class PlaybackRequest implements AutoCloseable {
    private final String guildId;
    private final Member member;
    private final String voiceId;
    private final RequestGroup group;
    private long order;
    private final Song originalSong;
    private boolean cancelled;

    private PlaybackRequest(String guildId, Member member, String originalVoice) {
      this.guildId = guildId;
      this.member = member;
      this.voiceId = originalVoice;
      this.originalSong = getCurrentSong(guildId);
      group = requests.compute(guildId, (key, existing) -> {
        RequestGroup current = existing == null ? new RequestGroup() : existing;
        order = ++current.nextOrder;
        current.active.add(this);
        return current;
      });
    }

    public boolean play(Guild guild, GuildMessageChannel channel, Song song, UserLanguage language) {
      return commit(() -> {
        var state = states.get(guildId);
        boolean shuffle = state != null && state.shuffleMode();
        return enqueueSong(guild, member, channel, song, shuffle, language, this) && shuffle;
      });
    }

    public void queueSong(Guild guild, GuildMessageChannel channel, Song song, UserLanguage language) {
      commit(() -> enqueueSong(guild, member, channel, song, false, language, this));
    }

    public void replaceQueue(Guild guild, GuildMessageChannel channel, List<Song> songs,
        boolean shuffle, UserLanguage language) {
      commit(true, () -> {
        replaceQueueWithSongs(guild, member, channel, songs, shuffle, language, this);
        return null;
      });
    }

    // Record the change while holding both locks, before any fallible Discord updates.
    private void recordMutation(boolean replacement) {
      group.latestMutation = Math.max(group.latestMutation, order);
      if (replacement) {
        group.latestReplacement = order;
      }
    }

    public <T> T commit(Supplier<T> operation) {
      return commit(false, operation);
    }

    private <T> T commit(boolean replacement, Supplier<T> operation) {
      synchronized (group) {
        if (cancelled || !group.active.contains(this)) {
          throw new UserFacingException("Die Anfrage wurde gestoppt.", "The request was stopped.");
        }
        if (!Objects.equals(voiceId, voiceId(member))) {
          throw channelChanged();
        }
        // Single-song requests can finish out of order unless the queue was replaced.
        if (order < (replacement ? group.latestMutation : group.latestReplacement)) {
          throw new UserFacingException(
              "Eine neuere Anfrage hat die Warteschlange bereits geändert.",
              "A newer request has already changed the queue."
          );
        }
        return operation.get();
      }
    }

    @Override
    public void close() {
      requests.computeIfPresent(guildId, (key, current) -> {
        current.active.remove(this);
        return current.active.isEmpty() ? null : current;
      });
    }
  }

  public void stop(String guildId) {
    stop(guildId, null, null);
  }

  public void stop(Guild guild, Member member) {
    stop(guild.getId(), guild, Objects.requireNonNull(member));
  }

  private void stop(String guildId, Guild guild, Member member) {
    // Keep the group alive until stop finishes, even if the last lookup completes.
    try (var marker = new PlaybackRequest(guildId, null, null)) {
      synchronized (marker.group) {
        boolean hasState = states.containsKey(guildId);
        String stopChannel = voiceId(member);
        if (member != null) {
          boolean pendingHere = stopChannel != null && marker.group.active.stream()
              .anyMatch(request -> !request.cancelled && stopChannel.equals(request.voiceId));
          if (hasState || !pendingHere) {
            requireVoiceChannel(member, guild, true);
          }
        }
        for (var request : marker.group.active) {
          if (hasState || member == null || Objects.equals(stopChannel, request.voiceId)) {
            request.cancelled = true;
          }
        }
        if (hasState) {
          stopSession(guildId);
        }
      }
    }
  }

  private void stopSession(String guildId) {
    GuildPlaybackState state = states.get(guildId);
    requireActiveState(state);
    synchronized (state.lock()) {
      requireActiveState(state);
      retireState(state);
    }
    try {
      flushListeningStats(guildId);
      cancelPersist(guildId);
      disconnect(state);
      deleteRetiredSession(state);
    } catch (SQLException exception) {
      throw new IllegalStateException("Failed to delete playback session.", exception);
    } finally {
      states.remove(guildId, state);
    }
  }

  private void retireState(GuildPlaybackState state) {
    synchronized (state.lock()) {
      state.retire();
      cancelIdleDisconnect(state);
      state.audioPlayer().stopTrack();
    }
  }

  public int setVolume(String guildId, double multiplier) {
    GuildPlaybackState state = requireStateWithPlayback(guildId);
    int percent = Math.max(0, Math.min((int) Math.round(multiplier * 100), 200));
    state.audioPlayer().setVolume(percent);
    syncControlMessage(guildId);
    schedulePersist(guildId);
    return percent;
  }

  public RepeatMode toggleTrackLoop(String guildId) {
    GuildPlaybackState state = requireStateWithPlayback(guildId);
    RepeatMode nextMode = state.repeatMode() == RepeatMode.TRACK ? RepeatMode.OFF : RepeatMode.TRACK;
    state.setRepeatMode(nextMode);
    syncControlMessage(guildId);
    schedulePersist(guildId);
    return nextMode;
  }

  public RepeatMode toggleQueueRepeat(String guildId) {
    GuildPlaybackState state = requireStateWithPlayback(guildId);
    RepeatMode nextMode = state.repeatMode() == RepeatMode.QUEUE ? RepeatMode.OFF : RepeatMode.QUEUE;
    state.setRepeatMode(nextMode);
    syncControlMessage(guildId);
    schedulePersist(guildId);
    return nextMode;
  }

  public boolean toggleShuffle(String guildId) {
    GuildPlaybackState state = requireStateWithPlayback(guildId);
    state.setShuffleMode(!state.shuffleMode());
    syncControlMessage(guildId);
    schedulePersist(guildId);
    return state.shuffleMode();
  }

  public void handleVoiceStateUpdate(GuildVoiceUpdateEvent event) {
    String guildId = event.getGuild().getId();
    GuildPlaybackState state = states.get(guildId);
    if (state == null) {
      return;
    }
    Member member = event.getMember();
    if (member.equals(event.getGuild().getSelfMember())) {
      handleBotVoiceChange(event, state);
      return;
    }
    if (member.getUser().isBot()) {
      return;
    }

    String userId = member.getId();
    String key = guildId + "-" + userId;
    Long startedAt = null;
    long now;
    synchronized (state.lock()) {
      String channelId = state.voiceChannelId();
      if (state.retired() || states.get(guildId) != state || channelId == null) {
        return;
      }
      now = state.listeningUntil(System.currentTimeMillis());
      if (event.getChannelLeft() != null && channelId.equals(event.getChannelLeft().getId())) {
        startedAt = activeListening.remove(key);
      }
      if (event.getChannelJoined() != null && channelId.equals(event.getChannelJoined().getId())
          && state.currentSong() != null && !state.audioPlayer().isPaused()) {
        activeListening.putIfAbsent(key, now);
      }
    }
    if (startedAt != null) {
      persistListeningSeconds(state, userId, startedAt, now);
    }
  }

  private void handleBotVoiceChange(GuildVoiceUpdateEvent event, GuildPlaybackState state) {
    AudioChannel left = event.getChannelLeft();
    if (left == null) {
      return;
    }
    AudioChannel joined = event.getChannelJoined();
    String id = state.guildId();
    // Take locks in the same order as a command commit. A disconnect must also
    // cancel lookups that could otherwise reconnect the bot after a kick.
    try (var marker = new PlaybackRequest(id, null, null)) {
      synchronized (marker.group) {
        synchronized (state.lock()) {
          if (state.retired() || states.get(id) != state || !state.voiceConnectionRequested()
              || !left.getId().equals(state.voiceChannelId())) {
            return;
          }
          if (joined != null && event.getGuild().getVoiceChannelById(joined.getId()) != null
              && canPlayIn(event.getGuild(), joined)) {
            flushListeningStats(id);
            state.setVoiceChannelId(joined.getId());
            initializeActiveListeners(id);
            schedulePersist(id);
            return;
          }
        }
        stop(id);
      }
    }
  }

  public void syncControlMessage(String guildId) {
    GuildPlaybackState state = states.get(guildId);
    if (state == null) {
      return;
    }

    Song song;
    int queueSize;
    String channelId;
    synchronized (state.lock()) {
      song = state.currentSong();
      channelId = state.textChannelId();
      if (state.retired() || song == null || channelId == null) {
        return;
      }
      queueSize = state.queueSize();
    }

    GuildMessageChannel channel = jda.getChannelById(GuildMessageChannel.class, channelId);
    if (channel == null || !channel.getGuild().getSelfMember().hasPermission(channel, Permission.MESSAGE_SEND)) {
      return;
    }

    var controls = ComponentFactory.buildNowPlaying(
        song, queueSize, state.audioPlayer().getVolume(), state.audioPlayer().isPaused(),
        state.shuffleMode(), state.repeatMode(), state.language()
    );
    try {
      if (state.controlMessageId() != null) {
        channel.retrieveMessageById(state.controlMessageId())
            .flatMap(message -> message.editMessageComponents(controls).useComponentsV2())
            .complete();
        return;
      }
    } catch (Exception exception) {
      LOGGER.log(Level.FINE, "Failed to update playback controls.", exception);
    }

    if (state.retired() || state.currentSong() != song || !channelId.equals(state.textChannelId())) {
      return;
    }
    var message = channel.sendMessageComponents(controls).useComponentsV2().complete();
    state.setControlMessageId(message.getId());
    schedulePersist(guildId);
  }

  public void disableControlMessage(String guildId) {
    GuildPlaybackState state = states.get(guildId);
    if (state == null || state.controlMessageId() == null || state.textChannelId() == null) {
      return;
    }

    GuildMessageChannel channel = jda.getChannelById(
        GuildMessageChannel.class,
        state.textChannelId()
    );
    if (channel == null) {
      return;
    }

    try {
      channel.retrieveMessageById(state.controlMessageId())
          .flatMap(message -> message.editMessageComponents(ComponentFactory.buildInactivePlayer(state.language()))
              .useComponentsV2())
          .complete();
    } catch (Exception ignored) {
      // cleanup errors are non-fatal
    }
  }

  public void sendPlaybackNotice(String guildId, String title, String description) {
    GuildPlaybackState state = states.get(guildId);
    if (state == null || state.textChannelId() == null) {
      return;
    }

    GuildMessageChannel channel = jda.getChannelById(
        GuildMessageChannel.class,
        state.textChannelId()
    );
    if (channel == null) {
      return;
    }

    channel.sendMessageComponents(ComponentFactory.createInfo(title, description))
        .useComponentsV2()
        .queue();
  }

  public int activePlaybackCount() {
    return (int) states.values().stream().filter(state -> state.currentSong() != null).count();
  }

  private void requireRunning() {
    if (shuttingDown) {
      throw new IllegalStateException("Playback service is shutting down.");
    }
  }

  private synchronized GuildPlaybackState getOrCreateState(Guild guild) {
    requireRunning();
    return states.computeIfAbsent(guild.getId(), ignored -> {
      if (playerManager == null) {
        // The Boocord API provides direct stream URLs.
        var manager = new DefaultAudioPlayerManager();
        try {
          manager.registerSourceManager(new HttpAudioSourceManager());
          playerManager = manager;
        } catch (RuntimeException | Error failure) {
          manager.shutdown();
          throw failure;
        }
      }
      var audioPlayer = playerManager.createPlayer();
      audioPlayer.setVolume(config.player().defaultVolumePercent());
      GuildPlaybackState state = new GuildPlaybackState(guild.getId(), audioPlayer);
      audioPlayer.addListener(new AudioEventAdapter() {
        @Override
        public void onTrackEnd(
            com.sedmelluq.discord.lavaplayer.player.AudioPlayer player,
            AudioTrack track,
            AudioTrackEndReason endReason
        ) {
          if (endReason.mayStartNext) {
            state.recordTrackEnd(track);
            // An empty stream can report FINISHED without advancing past its first frame.
            // Read the position before Lavaplayer detaches the executor after this callback.
            boolean failed = endReason != AudioTrackEndReason.FINISHED || track.getPosition() <= 0;
            state.dispatch(scheduler, () -> finishTrack(guild, state, track, failed));
          }
        }

        @Override
        public void onTrackException(
            com.sedmelluq.discord.lavaplayer.player.AudioPlayer player,
            AudioTrack track,
            FriendlyException exception
        ) {
          state.recordTrackEnd(track);
          state.dispatch(scheduler, () -> finishTrack(guild, state, track, true));
        }

        @Override
        public void onTrackStuck(
            com.sedmelluq.discord.lavaplayer.player.AudioPlayer player,
            AudioTrack track,
            long thresholdMs
        ) {
          state.recordTrackEnd(track);
          state.dispatch(scheduler, () -> finishTrack(guild, state, track, true));
        }
      });
      return state;
    });
  }

  private void finishTrack(Guild guild, GuildPlaybackState state, AudioTrack track, boolean failed) {
    synchronized (state.lock()) {
      // Exception, stuck and end events can all arrive for the same track.
      if (state.retired() || state.currentTrack() != track || states.get(guild.getId()) != state) {
        return;
      }
      flushListeningStats(guild.getId());
      if (failed) {
        state.audioPlayer().stopTrack();
      }
      advance(guild, state, failed);
    }
  }

  // Called under the guild lock. Only a natural end can repeat or refill a queue.
  private void advance(Guild guild, GuildPlaybackState state, boolean failed) {
    Song ended = state.currentSong() != null ? state.currentSong() : state.pendingSong();
    if (failed) {
      state.recordFailure(ended);
    }
    state.clearPlayback();
    if (!failed && state.repeatMode() == RepeatMode.QUEUE) {
      state.enqueue(ended, true);
    }
    var next = !failed && state.repeatMode() == RepeatMode.TRACK
        ? ended.withAutomatic(true) : state.pollNext();
    if (next != null) {
      startSong(guild, state, next, false);
    } else if (!failed && state.shuffleMode()) {
      long version = state.loadVersion();
      scheduler.execute(() -> refillShuffle(guild, state, version));
    } else {
      markIdle(state);
    }
    if (failed) {
      UserLanguage language = state.language();
      sendPlaybackNotice(
          guild.getId(),
          language.text("Wiedergabeproblem", "Playback problem"),
          language.text("Der Song „", "The song “")
              + StringSanitizer.sanitizeLine(ended.name(), language.text("Unbekannter Song", "Unknown song"), 80)
              + language.text("“ wurde wegen eines Fehlers übersprungen.", "” was skipped because of an error.")
      );
    }
  }

  private void refillShuffle(Guild guild, GuildPlaybackState state, long version) {
    List<Song> songs;
    try {
      songs = ShuffleUtils.shuffledCopy(apiClient.getAllSongs());
    } catch (RuntimeException exception) {
      LOGGER.log(Level.WARNING, "Failed to refill the shuffle queue.", exception);
      songs = List.of();
    }
    synchronized (state.lock()) {
      if (state.retired() || state.loadVersion() != version || states.get(guild.getId()) != state) {
        return;
      }
      if (state.shuffleMode()) {
        songs.stream().map(apiClient::toSessionSong).filter(Objects::nonNull)
            .filter(state::canRefill).forEach(song -> state.enqueue(song, true));
      }
      var next = state.pollNext();
      if (next != null) {
        startSong(guild, state, next, false);
      } else {
        markIdle(state);
      }
    }
  }

  private void markIdle(GuildPlaybackState state) {
    scheduleIdleDisconnect(state);
    schedulePersist(state.guildId());
    state.dispatch(scheduler, () -> {
      if (!state.retired() && state.currentSong() == null && state.pendingSong() == null) {
        disableControlMessage(state.guildId());
      }
    });
  }

  // Reserve the song before releasing the guild lock, including between two queued songs.
  private void startSong(Guild guild, GuildPlaybackState state, Song song, boolean replacingCurrent) {
    Song sanitized = apiClient.toSessionSong(song).withAutomatic(song.automatic());
    cancelIdleDisconnect(state);
    if (replacingCurrent) {
      flushListeningStats(guild.getId());
      state.audioPlayer().stopTrack();
    }
    long version = state.beginLoad(sanitized);
    // Shutdown snapshots every guild under its lock before closing Lavaplayer.
    // Leave the next track reserved for that snapshot instead of reporting a failure.
    if (shuttingDown) {
      return;
    }
    CompletableFuture<AudioTrack> loading;
    try {
      loading = sanitized.streamUrl() == null
          ? CompletableFuture.failedFuture(new IllegalStateException("The song has no valid audio URL."))
          : loadTrack(sanitized, state);
    } catch (RuntimeException exception) {
      loading = CompletableFuture.failedFuture(exception);
    }
    loading.whenComplete((track, error) -> state.dispatch(scheduler,
        () -> finishLoad(guild, state, version, track, error)));
  }

  private void finishLoad(Guild guild, GuildPlaybackState state, long version, AudioTrack track, Throwable error) {
    synchronized (state.lock()) {
      if (shuttingDown || state.retired() || state.loadVersion() != version || states.get(guild.getId()) != state) {
        return;
      }
      if (error != null) {
        LOGGER.log(Level.WARNING, "Failed to load track.", error);
        advance(guild, state, true);
        return;
      }

      try {
        AudioChannel voiceChannel = guild.getVoiceChannelById(state.voiceChannelId());
        GuildMessageChannel textChannel = jda.getChannelById(GuildMessageChannel.class, state.textChannelId());
        connect(guild, state, voiceChannel, textChannel);
      } catch (RuntimeException exception) {
        LOGGER.log(Level.WARNING, "Cannot connect for playback in guild " + guild.getId(), exception);
        // A channel failure says nothing about the stream. Stop outside the guild
        // lock, in command lock order, without touching a replacement session.
        state.dispatch(scheduler, () -> {
          try (var marker = new PlaybackRequest(state.guildId(), null, null)) {
            synchronized (marker.group) {
              synchronized (state.lock()) {
                if (state.retired() || state.loadVersion() != version || states.get(state.guildId()) != state) {
                  return;
                }
              }
              stop(state.guildId());
            }
          }
        });
        return;
      }
      try {
        state.activate(track);
        state.audioPlayer().startTrack(track, false);
        state.touch();
      } catch (RuntimeException exception) {
        LOGGER.log(Level.WARNING, "Failed to start playback in guild " + guild.getId(), exception);
        state.audioPlayer().stopTrack();
        advance(guild, state, true);
        return;
      }
      if (!state.audioPlayer().isPaused()) {
        initializeActiveListeners(guild.getId());
      }
    }
    schedulePersist(guild.getId());
    syncControlMessage(guild.getId());
  }

  private CompletableFuture<AudioTrack> loadTrack(Song song, GuildPlaybackState state) {
    CompletableFuture<AudioTrack> future = new CompletableFuture<>();
    playerManager.loadItemOrdered(state, song.streamUrl(), new AudioLoadResultHandler() {
      @Override
      public void trackLoaded(AudioTrack track) {
        track.setUserData(song);
        future.complete(track);
      }

      @Override
      public void playlistLoaded(AudioPlaylist playlist) {
        AudioTrack selectedTrack = playlist.getSelectedTrack();
        if (selectedTrack == null && !playlist.getTracks().isEmpty()) {
          selectedTrack = playlist.getTracks().get(0);
        }

        if (selectedTrack == null) {
          future.completeExceptionally(new IllegalStateException("No audio source found."));
          return;
        }

        selectedTrack.setUserData(song);
        future.complete(selectedTrack);
      }

      @Override
      public void noMatches() {
        future.completeExceptionally(new IllegalStateException("No audio source found."));
      }

      @Override
      public void loadFailed(FriendlyException exception) {
        future.completeExceptionally(exception);
      }
    });
    return future;
  }

  private GuildPlaybackState requireStateWithPlayback(String guildId) {
    GuildPlaybackState state = states.get(guildId);
    requireActiveState(state);
    synchronized (state.lock()) {
      if (state.currentSong() == null && state.pendingSong() == null) {
        throw new UserFacingException(
            "Aktuell wird keine Musik abgespielt.",
            "No music is currently playing."
        );
      }
    }
    return state;
  }

  private void requireActiveState(GuildPlaybackState state) {
    if (state == null || state.retired() || states.get(state.guildId()) != state) {
      throw new UserFacingException(
          "Aktuell wird keine Musik abgespielt.",
          "No music is currently playing."
      );
    }
  }

  private void connect(
      Guild guild,
      GuildPlaybackState state,
      AudioChannel voiceChannel,
      GuildMessageChannel textChannel
  ) {
    var audioManager = guild.getAudioManager();
    AudioChannel connected = audioManager.getConnectedChannel();
    // AudioManager can observe a moderator move before the voice event is delivered.
    // Only follow moves of an existing connection, never redirect a first request.
    if (connected != null && state.voiceConnectionRequested()) {
      voiceChannel = guild.getVoiceChannelById(connected.getId());
    }
    if (voiceChannel == null || textChannel == null
        || (connected != null && !voiceChannel.getId().equals(connected.getId()))
        || !canPlayIn(guild, voiceChannel)) {
      throw channelChanged();
    }
    audioManager.setSendingHandler(state.sendHandler());
    audioManager.setSelfDeafened(true);

    // A null connection after the first request can mean a kick whose event
    // has not arrived yet. Only a new session may initiate a connection.
    if (connected == null && !state.voiceConnectionRequested()) {
      audioManager.openAudioConnection(voiceChannel);
    }

    state.markVoiceConnectionRequested();
    state.setVoiceChannelId(voiceChannel.getId());
    state.setTextChannelId(textChannel.getId());
  }

  private void disconnect(GuildPlaybackState state) {
    Guild guild = jda.getGuildById(state.guildId());
    if (guild != null) {
      guild.getAudioManager().closeAudioConnection();
      guild.getAudioManager().setSendingHandler(null);
    }
    cancelIdleDisconnect(state);
    disableControlMessage(state.guildId());
  }

  private void schedulePersist(String guildId) {
    ScheduledFuture<?> existing = persistTasks.get(guildId);
    if (existing != null) {
      existing.cancel(false);
    }

    AtomicReference<ScheduledFuture<?>> taskReference = new AtomicReference<>();
    ScheduledFuture<?> future = scheduler.schedule(() -> {
      try {
        GuildPlaybackState state = states.get(guildId);
        if (state != null) {
          persistState(state, false);
        }
      } finally {
        persistTasks.remove(guildId, taskReference.get());
      }
    }, 250, TimeUnit.MILLISECONDS);
    taskReference.set(future);
    persistTasks.put(guildId, future);
  }

  // Serialize SQL per guild without blocking normal player actions on database I/O.
  private void deleteRetiredSession(GuildPlaybackState state) throws SQLException {
    synchronized (state.persistenceLock()) {
      databaseService.deletePlaybackSession(state.guildId());
    }
  }

  private void persistState(GuildPlaybackState state, boolean retireAfterSnapshot) {
    synchronized (state.persistenceLock()) {
      writeSnapshot(state, retireAfterSnapshot);
    }
  }

  private void writeSnapshot(GuildPlaybackState state, boolean retireAfterSnapshot) {
    PlaybackSession snapshot;
    boolean deleteSession;
    synchronized (state.lock()) {
      if (state.retired()) {
        return;
      }
      Song song = state.pendingSong() != null ? state.pendingSong() : state.currentSong();
      deleteSession = song == null && state.queueSize() == 0;
      snapshot = deleteSession ? null : new PlaybackSession(
          state.guildId(),
          state.voiceChannelId(),
          state.textChannelId(),
          state.controlMessageId(),
          song,
          state.queue(),
          state.shuffleMode(),
          song != null,
          state.audioPlayer().isPaused(),
          state.audioPlayer().getVolume(),
          state.repeatMode().toDatabaseValue()
      );
      if (retireAfterSnapshot) {
        retireState(state);
      }
    }
    if (retireAfterSnapshot) {
      flushListeningStats(state.guildId());
    }

    try {
      if (deleteSession) {
        databaseService.deletePlaybackSession(state.guildId());
      } else {
        databaseService.savePlaybackSession(snapshot);
      }
    } catch (SQLException exception) {
      LOGGER.log(Level.WARNING, "Failed to save playback session for guild " + state.guildId(), exception);
    }
  }

  private void scheduleIdleDisconnect(GuildPlaybackState state) {
    // Pause belongs to the exhausted queue, not the next playback request.
    if (state.audioPlayer().isPaused()) {
      state.audioPlayer().setPaused(false);
    }
    cancelIdleDisconnect(state);
    long version = state.loadVersion();
    ScheduledFuture<?> future = scheduler.schedule(() -> {
      synchronized (state.lock()) {
        if (state.retired() || state.loadVersion() != version || states.get(state.guildId()) != state
            || state.currentSong() != null || state.pendingSong() != null || state.queueSize() != 0) {
          return;
        }
        retireState(state);
      }

      try {
        cancelPersist(state.guildId());
        disconnect(state);
        deleteRetiredSession(state);
      } catch (SQLException exception) {
        LOGGER.log(Level.WARNING, "Cleanup after idle disconnect failed.", exception);
      } finally {
        states.remove(state.guildId(), state);
      }
    }, config.player().idleTimeoutMs(), TimeUnit.MILLISECONDS);
    state.setIdleDisconnectFuture(future);
  }

  private void cancelIdleDisconnect(GuildPlaybackState state) {
    ScheduledFuture<?> future = state.idleDisconnectFuture();
    if (future != null) {
      future.cancel(false);
      state.setIdleDisconnectFuture(null);
    }
  }

  private void cancelPersist(String guildId) {
    ScheduledFuture<?> future = persistTasks.remove(guildId);
    if (future != null) {
      future.cancel(false);
    }
  }

  private void initializeActiveListeners(String guildId) {
    GuildPlaybackState state = states.get(guildId);
    if (state == null || state.voiceChannelId() == null || state.currentSong() == null || state.audioPlayer().isPaused()) {
      return;
    }

    Guild guild = jda.getGuildById(guildId);
    if (guild == null) {
      return;
    }

    AudioChannel channel = guild.getVoiceChannelById(state.voiceChannelId());
    if (channel == null) {
      return;
    }

    long now = System.currentTimeMillis();
    for (Member member : channel.getMembers()) {
      if (!member.getUser().isBot()) {
        activeListening.putIfAbsent(guildId + "-" + member.getId(), now);
      }
    }
  }

  private void flushListeningStats(String guildId) {
    GuildPlaybackState state = states.get(guildId);
    if (state == null) {
      return;
    }
    long endedAt = state.listeningUntil(System.currentTimeMillis());
    List<String> keys = activeListening.keySet().stream()
        .filter(key -> key.startsWith(guildId + "-"))
        .toList();
    for (String key : keys) {
      Long startedAt = activeListening.remove(key);
      if (startedAt == null) {
        continue;
      }
      persistListeningSeconds(state, key.substring(guildId.length() + 1), startedAt, endedAt);
    }
  }

  private void persistListeningSeconds(GuildPlaybackState state, String userId, long startedAt, long endedAt) {
    long seconds = state.accountListeningMillis(userId, endedAt - startedAt);
    if (seconds <= 0) {
      return;
    }

    try {
      databaseService.updateUserStats(userId, seconds);
    } catch (SQLException exception) {
      LOGGER.log(Level.WARNING, "Failed to save listening time.", exception);
    }
  }

  public record QueueSnapshot(Song currentSong, List<Song> upcomingSongs) {
    public QueueSnapshot {
      upcomingSongs = upcomingSongs == null ? List.of() : List.copyOf(upcomingSongs);
    }
  }
}
