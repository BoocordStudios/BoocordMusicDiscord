package com.boocord.music.audio;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.boocord.music.api.BoocordApiClient;
import com.boocord.music.config.BotConfig;
import com.boocord.music.db.DatabaseService;
import com.boocord.music.discord.InteractionListener;
import com.boocord.music.discord.PaginationService;
import com.boocord.music.model.PlaybackSession;
import com.boocord.music.model.RepeatMode;
import com.boocord.music.model.Song;
import com.boocord.music.model.UserLanguage;
import com.boocord.music.util.UserFacingException;
import com.google.gson.Gson;
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.player.event.AudioEventListener;
import com.sedmelluq.discord.lavaplayer.player.event.TrackEndEvent;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackEndReason;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.managers.AudioManager;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class PlaybackConcurrencyTest {
  private final Guild guild = mock(Guild.class);
  private final SelfMember member = mock(SelfMember.class, RETURNS_DEEP_STUBS);
  private final GuildMessageChannel text = mock(GuildMessageChannel.class, RETURNS_DEEP_STUBS);
  private final AudioPlayer player = mock(AudioPlayer.class);
  private final AudioManager audio = mock(AudioManager.class);
  private final BlockingQueue<Load> loads = new LinkedBlockingQueue<>();
  private PlaybackService service;
  private BoocordApiClient api;
  private final DatabaseService database = mock(DatabaseService.class);

  @BeforeEach
  void setUp() {
    JDA jda = mock(JDA.class);
    VoiceChannel voice = mock(VoiceChannel.class, withSettings().extraInterfaces(AudioChannelUnion.class));
    when(guild.getId()).thenReturn("1");
    when(guild.getSelfMember()).thenReturn(member);
    when(guild.getAudioManager()).thenReturn(audio);
    when(guild.getVoiceChannelById("2")).thenReturn(voice);
    when(voice.getId()).thenReturn("2");
    when(member.getVoiceState().inAudioChannel()).thenReturn(true);
    when(member.getVoiceState().getChannel()).thenReturn((AudioChannelUnion) voice);
    when(member.hasPermission(voice, Permission.VOICE_CONNECT, Permission.VOICE_SPEAK)).thenReturn(true);
    when(text.getId()).thenReturn("3");
    when(text.getGuild()).thenReturn(guild);
    when(jda.getGuildById("1")).thenReturn(guild);
    when(jda.getChannelById(GuildMessageChannel.class, "3")).thenReturn(text);

    AudioPlayerManager manager = mock(AudioPlayerManager.class);
    when(manager.createPlayer()).thenReturn(player);
    when(player.startTrack(any(), eq(false))).thenReturn(true);
    when(manager.loadItemOrdered(any(), anyString(), any())).thenAnswer(invocation -> {
      loads.add(new Load(invocation.getArgument(1), invocation.getArgument(2)));
      return CompletableFuture.completedFuture(null);
    });
    BotConfig config = new BotConfig("", null, new BotConfig.ApiConfig(1000, 0, 0, 0),
        new BotConfig.PlayerConfig(60000, 100));
    api = spy(new BoocordApiClient(config.api()));
    doReturn(List.of()).when(api).getAllSongs();
    service = new PlaybackService(jda, config, api, database, manager);
  }

  @AfterEach
  void shutDown() {
    service.shutdown();
  }

  @Test
  void secondRequestWaitsForFirstLoadAndTrackEndNeverWaitsForStateLock() throws Exception {
    enqueue(1, false);
    enqueue(2, false);
    AudioTrack track = start(1);
    assertTrue(loads.isEmpty());
    assertEquals(2, service.getQueueSnapshot("1").upcomingSongs().get(0).id());
    var listener = ArgumentCaptor.forClass(AudioEventListener.class);
    verify(player).addListener(listener.capture());
    var end = new TrackEndEvent(player, track, AudioTrackEndReason.FINISHED);
    // Lavaplayer dispatches under its track switch lock. The callback must return
    // even while a command holds the guild lock and is about to call stopTrack.
    synchronized (service.getState("1").lock()) {
      CompletableFuture.runAsync(() -> listener.getValue().onEvent(end)).get(2, TimeUnit.SECONDS);
    }
    start(2);
    enqueue(3, false);
    listener.getValue().onEvent(end);
    awaitEvents(service.getState("1"));
    assertEquals(2, service.getCurrentSong("1").id());
    assertEquals(3, service.getQueueSnapshot("1").upcomingSongs().get(0).id());
    assertTrue(loads.isEmpty());
  }

  @Test
  void skipDuringLoadDiscardsLateResult() throws Exception {
    enqueue(1, false);
    enqueue(2, false);
    var stale = load(1);
    service.skip("1");
    start(2);
    stale.trackLoaded(mock(AudioTrack.class));
    awaitEvents(service.getState("1"));
    verify(player, times(1)).startTrack(any(), eq(false));
    assertEquals(2, service.getCurrentSong("1").id());
  }

  @Test
  void duplicatePauseAndResumeCommandsAreIdempotent() throws Exception {
    AtomicBoolean paused = new AtomicBoolean();
    when(player.isPaused()).thenAnswer(invocation -> paused.get());
    doAnswer(invocation -> {
      paused.set(invocation.getArgument(0));
      return null;
    }).when(player).setPaused(anyBoolean());
    enqueue(1, false);
    start(1);
    service.setPaused("1", true);
    service.setPaused("1", true);
    assertTrue(paused.get());
    service.setPaused("1", false);
    service.setPaused("1", false);
    assertFalse(paused.get());
    verify(player).setPaused(true);
    verify(player).setPaused(false);
  }

  @Test
  void stoppedInitialLoadCannotReconnectOrOverwriteNewSession() throws Exception {
    enqueue(1, false);
    var stale = load(1);
    var stopped = service.getState("1");
    service.stop("1");
    assertNull(service.getState("1"));
    enqueue(2, false);
    start(2);
    stale.trackLoaded(mock(AudioTrack.class));
    assertTrue(stopped.retired());
    verify(player, times(1)).startTrack(any(), eq(false));
    verify(audio, times(1)).openAudioConnection(any());
    assertEquals(2, service.getCurrentSong("1").id());
  }

  @Test
  void stoppingDuringReplacementInvalidatesItsCallback() throws Exception {
    enqueue(1, false);
    start(1);
    enqueue(2, true);
    var stale = load(2);
    service.stop("1");
    stale.trackLoaded(mock(AudioTrack.class));
    verify(player, times(1)).startTrack(any(), eq(false));
    assertNull(service.getState("1"));
  }

  @Test
  void failedTrackRepeatAdvancesWithoutRetryingTheBrokenSong() throws Exception {
    enqueue(1, false);
    enqueue(2, false);
    AudioTrack first = start(1);
    service.getState("1").setRepeatMode(RepeatMode.TRACK);
    var listener = ArgumentCaptor.forClass(AudioEventListener.class);
    verify(player).addListener(listener.capture());
    listener.getValue().onEvent(new TrackEndEvent(player, first, AudioTrackEndReason.FINISHED));
    load(1).noMatches();
    start(2);
    assertTrue(loads.isEmpty());
  }

  @Test
  @SuppressWarnings("unchecked")
  void stopDuringApiSearchPreventsLateReconnect() throws Exception {
    enqueue(1, false);
    start(1);
    var api = mock(BoocordApiClient.class);
    var db = mock(DatabaseService.class);
    when(db.getUserLanguage("4")).thenReturn(UserLanguage.GERMAN);
    var listener = new InteractionListener(api, db, service, mock(PaginationService.class));
    var event = mock(SlashCommandInteractionEvent.class, RETURNS_DEEP_STUBS);
    when(event.getName()).thenReturn("play");
    when(event.getGuild()).thenReturn(guild);
    when(event.getMember()).thenReturn(member);
    when(event.getUser().getId()).thenReturn("4");
    when(event.getGuildChannel().getId()).thenReturn("3");
    when(event.getOption("query").getAsString()).thenReturn("second");
    var edit = mock(WebhookMessageEditAction.class, RETURNS_SELF);
    when(event.getHook().editOriginalComponents(anyList())).thenReturn(edit);
    var deferred = event.deferReply();
    doAnswer(call -> {
      call.<Consumer<Object>>getArgument(0).accept(event.getHook());
      return null;
    }).when(deferred).queue(any(), any());
    var searching = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(api.resolvePlayQuery("second")).thenAnswer(call -> {
      searching.countDown();
      assertTrue(release.await(5, TimeUnit.SECONDS));
      return song(2);
    });
    try {
      listener.onSlashCommandInteraction(event);
      assertTrue(searching.await(5, TimeUnit.SECONDS));
      service.stop("1");
      release.countDown();
      verify(edit, timeout(5000)).queue();
      assertNull(service.getState("1"));
      assertTrue(loads.isEmpty());
      verify(audio, times(1)).openAudioConnection(any());
    } finally {
      release.countDown();
      listener.shutdown();
    }
  }

  @Test
  void delayedShuffleSearchDoesNotInterruptAnotherRequestThatAlreadyStarted() throws Exception {
    enqueue(1, false);
    start(1);
    service.getState("1").setShuffleMode(true);
    try (var a = service.beginRequest("1", member); var b = service.beginRequest("1", member)) {
      assertTrue(b.play(guild, text, song(2), UserLanguage.GERMAN));
      start(2);
      assertFalse(a.play(guild, text, song(3), UserLanguage.GERMAN));
      assertEquals(2, service.getCurrentSong("1").id());
      assertEquals(3, service.getQueueSnapshot("1").upcomingSongs().get(0).id());
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void laterPlaySurvivesDelayedStopAcknowledgement() throws Exception {
    enqueue(1, false);
    start(1);
    var api = mock(BoocordApiClient.class);
    var db = mock(DatabaseService.class);
    when(db.getUserLanguage("4")).thenReturn(UserLanguage.GERMAN);
    var listener = new InteractionListener(api, db, service, mock(PaginationService.class));
    var stop = mock(SlashCommandInteractionEvent.class, RETURNS_DEEP_STUBS);
    var play = mock(SlashCommandInteractionEvent.class, RETURNS_DEEP_STUBS);
    for (var event : List.of(stop, play)) {
      when(event.getGuild()).thenReturn(guild);
      when(event.getMember()).thenReturn(member);
      when(event.getUser().getId()).thenReturn("4");
      when(event.getGuildChannel().getId()).thenReturn("3");
      var edit = mock(WebhookMessageEditAction.class, RETURNS_SELF);
      when(event.getHook().editOriginalComponents(anyList())).thenReturn(edit);
    }
    when(stop.getName()).thenReturn("stop");
    when(play.getName()).thenReturn("play");
    when(play.getOption("query").getAsString()).thenReturn("second");
    when(api.resolvePlayQuery("second")).thenReturn(song(2));
    var ack = new CompletableFuture<InteractionHook>();
    when(stop.deferReply().submit()).thenReturn(ack);
    var deferred = play.deferReply();
    doAnswer(call -> {
      call.<Consumer<Object>>getArgument(0).accept(play.getHook());
      return null;
    }).when(deferred).queue(any(), any());
    try {
      listener.onSlashCommandInteraction(stop);
      listener.onSlashCommandInteraction(play);
      verifyNoInteractions(api);
      ack.complete(stop.getHook());
      start(2);
      verify(audio).closeAudioConnection();
    } finally {
      listener.shutdown();
    }
  }

  @Test
  void delayedRegistrationAndFirstStartStayBoundToOriginalVoiceChannel() {
    var voice = member.getVoiceState();
    var original = voice.getChannel();
    var prepared = service.prepareRequest("1", member);
    var other = mock(AudioChannelUnion.class);
    when(other.getId()).thenReturn("9");
    when(member.hasPermission(other, Permission.VOICE_CONNECT, Permission.VOICE_SPEAK)).thenReturn(true);
    when(voice.getChannel()).thenReturn(other);
    try (var request = prepared.get()) {
      assertThrows(UserFacingException.class, () -> request.play(guild, text, song(1), UserLanguage.GERMAN));
    }
    when(voice.getChannel()).thenReturn(original, other);
    assertThrows(UserFacingException.class, () -> enqueue(2, false));
    assertNull(service.getState("1"));
    assertTrue(loads.isEmpty());
    verifyNoInteractions(audio);
  }

  @Test
  void channelChangeBetweenValidationAndEnqueueCannotRedirectPlayback() {
    enqueue(1, false);
    var voice = member.getVoiceState();
    var original = voice.getChannel();
    var other = mock(AudioChannelUnion.class);
    when(other.getId()).thenReturn("9");
    when(member.hasPermission(other, Permission.VOICE_CONNECT, Permission.VOICE_SPEAK)).thenReturn(true);
    when(voice.getChannel()).thenReturn(original, other);
    assertThrows(UserFacingException.class, () -> enqueue(2, false));
    when(voice.getChannel()).thenReturn(original, other);
    assertThrows(UserFacingException.class,
        () -> service.replaceQueueWithSongs(guild, member, text, List.of(song(3)), false));
    assertEquals("2", service.getState("1").voiceChannelId());
    assertTrue(service.getQueueSnapshot("1").upcomingSongs().isEmpty());
  }

  @Test
  void shuffleRequestsDuringLoadStayAheadOfCatalogInArrivalOrder() throws Exception {
    enqueue(1, false);
    start(1);
    service.getState("1").setShuffleMode(true);
    enqueue(5, false);
    enqueue(2, true);
    enqueue(3, true);
    enqueue(4, true);
    start(2);
    assertEquals(List.of(3, 4, 5), service.getQueueSnapshot("1").upcomingSongs().stream().map(Song::id).toList());
    assertTrue(loads.isEmpty());
  }

  @ParameterizedTest
  @EnumSource(value = RepeatMode.class, names = {"TRACK", "QUEUE"})
  void favoritesExcludePreviousSongAndStopAfterLastFavorite(RepeatMode mode) throws Exception {
    enqueue(1, false);
    var first = start(1);
    var state = service.getState("1");
    state.setRepeatMode(mode);
    state.setShuffleMode(true);
    service.replaceQueueWithSongs(guild, member, text, List.of(song(2)), false);
    finish(first);
    finish(start(2));
    awaitEvents(state);
    assertNull(service.getQueueSnapshot("1").currentSong());
    assertTrue(service.getQueueSnapshot("1").upcomingSongs().isEmpty());
    assertTrue(loads.isEmpty());
    assertFalse(state.shuffleMode());
  }

  @ParameterizedTest
  @EnumSource(value = RepeatMode.class, names = {"TRACK", "QUEUE"})
  void favoriteAlreadyPlayingIsCountedOnceAndIdleRepeatIsCleared(RepeatMode mode) throws Exception {
    enqueue(1, false);
    start(1);
    var state = service.getState("1");
    state.setRepeatMode(mode);
    service.replaceQueueWithSongs(guild, member, text, List.of(song(1), song(2)), false);
    assertEquals(RepeatMode.OFF, state.repeatMode());
    assertEquals(List.of(2), service.getQueueSnapshot("1").upcomingSongs().stream().map(Song::id).toList());
    service.skip("1");
    start(2);
    state.setRepeatMode(mode);
    service.skip("1");
    service.replaceQueueWithSongs(guild, member, text, List.of(song(3)), false);
    start(3);
    assertEquals(RepeatMode.OFF, state.repeatMode());
  }

  @ParameterizedTest
  @EnumSource(RepeatMode.class)
  void emptyStreamCannotLoopOrRefill(RepeatMode mode) throws Exception {
    enqueue(1, false);
    var track = start(1);
    var state = service.getState("1");
    state.setRepeatMode(mode);
    state.setShuffleMode(true);
    when(track.getPosition()).thenReturn(0L);
    finish(track);
    awaitEvents(state);
    assertNull(service.getQueueSnapshot("1").currentSong());
    assertTrue(loads.isEmpty());
  }

  @Test
  void delayedShuffleCannotEraseConfirmedSong() throws Exception {
    enqueue(1, false);
    start(1);
    try (var older = service.beginRequest("1", member)) {
      try (var newer = service.beginRequest("1", member)) {
        newer.queueSong(guild, text, song(2), UserLanguage.GERMAN);
      }
      assertThrows(UserFacingException.class,
          () -> older.replaceQueue(guild, text, List.of(song(3)), true, UserLanguage.GERMAN));
    }
    assertEquals(List.of(2), service.getQueueSnapshot("1").upcomingSongs().stream().map(Song::id).toList());
  }

  @Test
  void fractionsCarryAcrossListeningIntervalsPerUser() {
    var state = new GuildPlaybackState("1", player);
    assertEquals(0, state.accountListeningMillis("4", 900));
    assertEquals(0, state.accountListeningMillis("5", 900));
    assertEquals(1, state.accountListeningMillis("4", 900));
    assertEquals(800, state.listeningRemainder("4"));
    assertEquals(1, state.accountListeningMillis("4", 200));
  }

  @Test
  void favoritesSupersedePendingCatalogLoad() throws Exception {
    service.replaceQueueWithSongs(guild, member, text, List.of(song(1)), true);
    var catalog = load(1);
    service.replaceQueueWithSongs(guild, member, text, List.of(song(4)), false);
    catalog.trackLoaded(mock(AudioTrack.class));
    start(4);
    awaitEvents(service.getState("1"));
    verify(player, times(1)).startTrack(any(), eq(false));
    assertFalse(service.getState("1").shuffleMode());
  }

  @Test
  void favoritesCancelPendingRepeatBeforeItStarts() throws Exception {
    enqueue(1, false);
    var track = start(1);
    var state = service.getState("1");
    state.setRepeatMode(RepeatMode.TRACK);
    finish(track);
    var repeat = load(1);
    service.replaceQueueWithSongs(guild, member, text, List.of(song(4)), false);
    repeat.trackLoaded(mock(AudioTrack.class));
    start(4);
    awaitEvents(state);
    verify(player, times(2)).startTrack(any(), eq(false));
    assertTrue(state.queue().isEmpty());
  }

  @Test
  void favoritesKeepPendingManualRequest() throws Exception {
    enqueue(1, false);
    service.replaceQueueWithSongs(guild, member, text, List.of(song(4)), false);
    finish(start(1));
    start(4);
  }

  @Test
  void freshPlayAfterSkippingPausedLastTrackIsAudible() throws Exception {
    var paused = new AtomicBoolean();
    when(player.isPaused()).thenAnswer(call -> paused.get());
    doAnswer(call -> {
      paused.set(call.getArgument(0));
      return null;
    }).when(player).setPaused(anyBoolean());
    enqueue(1, false);
    start(1);
    service.setPaused("1", true);
    assertTrue(paused.get());
    service.skip("1");
    enqueue(2, false);
    start(2);
    assertFalse(paused.get());
  }

  @Test
  void catalogRefillExcludesFailedSongUntilExplicitRequest() throws Exception {
    doReturn(List.of(song(1), song(2))).when(api).getAllSongs();
    enqueue(1, false);
    enqueue(2, false);
    service.getState("1").setShuffleMode(true);
    load(1).noMatches();
    finish(start(2));
    start(2);
    assertTrue(service.getQueueSnapshot("1").upcomingSongs().isEmpty());
    enqueue(1, true);
    start(1);
  }

  @Test
  void queuedTrackEndDoesNotCountTimeWaitingForDiscord() throws Exception {
    var listener = mock(Member.class, RETURNS_DEEP_STUBS);
    when(listener.getId()).thenReturn("4");
    when(guild.getVoiceChannelById("2").getMembers()).thenReturn(List.of(listener));
    enqueue(1, false);
    var track = start(1);
    var state = service.getState("1");
    awaitEvents(state);
    var release = new CountDownLatch(1);
    state.dispatch(java.util.concurrent.ForkJoinPool.commonPool(), () -> {
      try {
        release.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    });
    try {
      finish(track);
      long elapsed = service.getCurrentSessionSeconds("1", "4");
      Thread.sleep(1100);
      assertEquals(elapsed, service.getCurrentSessionSeconds("1", "4"));
    } finally {
      release.countDown();
    }
    awaitEvents(state);
    assertNull(state.currentSong());
  }

  private void finish(AudioTrack track) {
    var listener = ArgumentCaptor.forClass(AudioEventListener.class);
    verify(player).addListener(listener.capture());
    listener.getValue().onEvent(new TrackEndEvent(player, track, AudioTrackEndReason.FINISHED));
  }

  private Song song(int id) {
    return new Song(id, "Song " + id, null, null, null, null, null,
        "https://music.boocord.com/" + id, null, null, null);
  }

  private void enqueue(int id, boolean immediately) {
    service.enqueueSong(guild, member, text, song(id), immediately);
  }

  private void awaitEvents(GuildPlaybackState state) throws Exception {
    CompletableFuture<Void> drained = new CompletableFuture<>();
    state.dispatch(Runnable::run, () -> drained.complete(null));
    drained.get(3, TimeUnit.SECONDS);
  }

  private AudioLoadResultHandler load(int id) throws InterruptedException {
    Load load = loads.poll(3, TimeUnit.SECONDS);
    assertNotNull(load, "Missing load for song " + id);
    assertEquals("https://music.boocord.com/" + id, load.url());
    return load.handler();
  }

  private AudioTrack start(int id) throws InterruptedException {
    AudioTrack track = mock(AudioTrack.class);
    when(track.getPosition()).thenReturn(60000L);
    load(id).trackLoaded(track);
    verify(player, timeout(3000)).startTrack(track, false);
    assertEquals(id, service.getCurrentSong("1").id());
    return track;
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void favoritesAfterRestartReplaceOnlyAutomaticLoads(boolean automatic) throws Exception {
    service.replaceQueueWithSongs(guild, member, text, List.of(song(1)), automatic);
    load(1);
    service.shutdown();
    var saved = ArgumentCaptor.forClass(PlaybackSession.class);
    verify(database, atLeastOnce()).savePlaybackSession(saved.capture());
    var gson = new Gson();
    var restored = gson.fromJson(gson.toJson(saved.getValue()), PlaybackSession.class);
    when(database.getPlaybackSessions()).thenReturn(List.of(restored));
    setUp();
    service.restoreSessions();
    var pending = load(1);
    service.replaceQueueWithSongs(guild, member, text, List.of(song(2)), false);
    var track = mock(AudioTrack.class);
    pending.trackLoaded(track);
    awaitEvents(service.getState("1"));
    if (automatic) {
      verify(player, never()).startTrack(track, false);
      start(2);
    } else {
      verify(player).startTrack(track, false);
      assertEquals(2, service.getQueueSnapshot("1").upcomingSongs().get(0).id());
    }
  }

  private record Load(String url, AudioLoadResultHandler handler) {}
}
