package com.boocord.music.audio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.boocord.music.api.BoocordApiClient;
import com.boocord.music.config.BotConfig;
import com.boocord.music.db.DatabaseService;
import com.boocord.music.model.PlaybackSession;
import com.boocord.music.model.Song;
import com.boocord.music.util.UserFacingException;
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.managers.AudioManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class PlaybackRestoreTest {
  private final JDA jda = mock(JDA.class);
  private final DatabaseService database = mock(DatabaseService.class);
  private final AudioPlayerManager manager = mock(AudioPlayerManager.class);
  private final AudioPlayer player = mock(AudioPlayer.class);
  private final Guild guild = mock(Guild.class);
  private final VoiceChannel voice = mock(VoiceChannel.class);
  private final Member listener = mock(Member.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
  private PlaybackService service;

  @BeforeEach
  void setUp() {
    SelfMember self = mock(SelfMember.class);
    GuildMessageChannel text = mock(GuildMessageChannel.class);
    when(jda.getGuildById("1")).thenReturn(guild);
    when(guild.getId()).thenReturn("1");
    when(guild.getSelfMember()).thenReturn(self);
    when(guild.getVoiceChannelById("2")).thenReturn(voice);
    when(voice.getId()).thenReturn("2");
    when(jda.getChannelById(GuildMessageChannel.class, "3")).thenReturn(text);
    when(text.getId()).thenReturn("3");
    when(text.getGuild()).thenReturn(guild);
    when(listener.getId()).thenReturn("4");
    when(self.hasPermission(voice, Permission.VOICE_CONNECT, Permission.VOICE_SPEAK)).thenReturn(true);
    when(guild.getAudioManager()).thenReturn(mock(AudioManager.class));
    when(manager.createPlayer()).thenReturn(player);
    BotConfig config = new BotConfig(null, null, null, new BotConfig.PlayerConfig(60000, 100));
    BoocordApiClient api = mock(BoocordApiClient.class);
    when(api.toSessionSong(any())).thenCallRealMethod();
    service = new PlaybackService(jda, config, api, database, manager);
  }

  @AfterEach
  void tearDown() {
    if (service != null) {
      service.shutdown();
    }
  }

  @Test
  void restoresPauseBeforeLoadingAndKeepsPendingSongAcrossAnotherShutdown() throws SQLException {
    Song first = song(1);
    when(database.getPlaybackSessions()).thenReturn(List.of(session("1", first, List.of(song(2)))));
    when(player.isPaused()).thenReturn(true);
    service.restoreSessions();

    // Leave the load callback pending, as with a stream that has not responded yet.
    assertEquals("playing=0 paused=0 loading=1 idle=0", service.playbackSummary());
    var order = inOrder(player, manager);
    order.verify(player).setPaused(true);
    order.verify(manager).loadItemOrdered(any(), eq(first.streamUrl()), any(AudioLoadResultHandler.class));
    service.shutdown();
    service = null;
    ArgumentCaptor<PlaybackSession> saved = ArgumentCaptor.forClass(PlaybackSession.class);
    verify(database, atLeastOnce()).savePlaybackSession(saved.capture());
    for (PlaybackSession snapshot : saved.getAllValues()) {
      assertEquals(1, snapshot.currentSong().id());
      assertEquals(List.of(song(2)), snapshot.queue());
      assertTrue(snapshot.paused());
    }
    verify(database, never()).deletePlaybackSession("1");
  }

  @Test
  void completedPausedLoadDoesNotCountPresentListenersUntilResume() throws Exception {
    when(voice.getMembers()).thenReturn(List.of(listener));
    completePausedRestore();
    assertEquals("playing=0 paused=1 loading=0 idle=0", service.playbackSummary());
    verify(voice, never()).getMembers();
    service.handleVoiceStateUpdate(voiceEvent(true));
    // The public counter reports whole seconds, so allow one full accounting interval.
    Thread.sleep(1100);
    assertEquals(0, service.getCurrentSessionSeconds("1", "4"));
    service.handleVoiceStateUpdate(voiceEvent(false));
    verify(database, never()).updateUserStats(eq("4"), anyLong());
    service.setPaused("1", false);
    verify(voice).getMembers();
    Thread.sleep(1100);
    GuildVoiceUpdateEvent leave = voiceEvent(false);
    CompletableFuture<Void> leaving = CompletableFuture.runAsync(() -> service.handleVoiceStateUpdate(leave));
    service.setPaused("1", true);
    leaving.get(3, TimeUnit.SECONDS);
    verify(database).updateUserStats(eq("4"), anyLong());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void delayedVoiceJoinCannotRestartAccountingAfterPauseOrStop(boolean stop) throws Exception {
    completePausedRestore();
    service.setPaused("1", false);
    GuildVoiceUpdateEvent join = voiceEvent(true);
    CountDownLatch entering = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    when(join.getMember()).thenAnswer(call -> {
      entering.countDown();
      assertTrue(release.await(5, TimeUnit.SECONDS));
      return listener;
    });
    CompletableFuture<Void> joined = CompletableFuture.runAsync(() -> service.handleVoiceStateUpdate(join));
    try {
      assertTrue(entering.await(3, TimeUnit.SECONDS));
      if (stop) {
        service.stop("1");
      } else {
        service.setPaused("1", true);
      }
    } finally {
      release.countDown();
    }
    joined.get(3, TimeUnit.SECONDS);
    Thread.sleep(1100);
    assertEquals(0, service.getCurrentSessionSeconds("1", "4"));
    service.handleVoiceStateUpdate(voiceEvent(false));
    verify(database, never()).updateUserStats(eq("4"), anyLong());
  }

  private void completePausedRestore() throws Exception {
    AtomicBoolean paused = new AtomicBoolean();
    when(player.isPaused()).thenAnswer(call -> paused.get());
    doAnswer(call -> {
      paused.set(call.getArgument(0));
      return null;
    }).when(player).setPaused(anyBoolean());
    when(player.startTrack(any(), eq(false))).thenReturn(true);
    when(database.getPlaybackSessions()).thenReturn(List.of(session("1", song(1), List.of())));
    service.restoreSessions();
    var handler = ArgumentCaptor.forClass(AudioLoadResultHandler.class);
    verify(manager).loadItemOrdered(any(), any(String.class), handler.capture());
    AudioTrack track = mock(AudioTrack.class);
    handler.getValue().trackLoaded(track);
    CompletableFuture<Void> drained = new CompletableFuture<>();
    service.getState("1").dispatch(Runnable::run, () -> drained.complete(null));
    drained.get(3, TimeUnit.SECONDS);
    verify(player).startTrack(track, false);
    assertTrue(paused.get());
  }

  private GuildVoiceUpdateEvent voiceEvent(boolean joining) {
    GuildVoiceUpdateEvent event = mock(GuildVoiceUpdateEvent.class);
    AudioChannelUnion channel = mock(AudioChannelUnion.class);
    when(channel.getId()).thenReturn("2");
    when(event.getGuild()).thenReturn(guild);
    when(event.getMember()).thenReturn(listener);
    when(event.getEntity()).thenReturn(listener);
    if (joining) {
      when(event.getChannelJoined()).thenReturn(channel);
    } else {
      when(event.getChannelLeft()).thenReturn(channel);
    }
    return event;
  }

  @Test
  void lateDisconnectEventCannotCauseReopenDuringLoad() throws Exception {
    when(database.getPlaybackSessions()).thenReturn(List.of(session("1", song(1), List.of())));
    service.restoreSessions();
    var state = service.getState("1");
    var callback = ArgumentCaptor.forClass(AudioLoadResultHandler.class);
    verify(manager).loadItemOrdered(any(), any(String.class), callback.capture());
    when(guild.getAudioManager().getConnectedChannel()).thenReturn(null);
    callback.getValue().trackLoaded(mock(AudioTrack.class));
    var drained = new CompletableFuture<Void>();
    state.dispatch(Runnable::run, () -> drained.complete(null));
    drained.get(3, TimeUnit.SECONDS);
    service.handleVoiceStateUpdate(botVoiceEvent(null));
    verify(guild.getAudioManager()).openAudioConnection(voice);
    assertNull(service.getState("1"));
  }

  @Test
  void loadFollowsPermittedMoveBeforeVoiceEventWithoutDiscardingSong() throws Exception {
    when(database.getPlaybackSessions()).thenReturn(List.of(session("1", song(1), List.of(song(2)))));
    service.restoreSessions();
    var state = service.getState("1");
    var callback = ArgumentCaptor.forClass(AudioLoadResultHandler.class);
    verify(manager).loadItemOrdered(any(), any(String.class), callback.capture());
    var moved = mock(VoiceChannel.class, org.mockito.Mockito.withSettings().extraInterfaces(AudioChannelUnion.class));
    var joined = (AudioChannelUnion) moved;
    when(moved.getId()).thenReturn("8");
    when(guild.getVoiceChannelById("8")).thenReturn(moved);
    when(guild.getSelfMember().hasPermission(moved, Permission.VOICE_CONNECT, Permission.VOICE_SPEAK))
        .thenReturn(true);
    when(guild.getAudioManager().getConnectedChannel()).thenReturn(joined);
    var track = mock(AudioTrack.class);
    when(player.startTrack(track, false)).thenReturn(true);
    callback.getValue().trackLoaded(track);
    var drained = new CompletableFuture<Void>();
    state.dispatch(Runnable::run, () -> drained.complete(null));
    drained.get(3, TimeUnit.SECONDS);
    assertEquals("8", state.voiceChannelId());
    service.handleVoiceStateUpdate(botVoiceEvent(joined));
    verify(player).startTrack(track, false);
    verify(guild.getAudioManager()).openAudioConnection(voice);
    verify(guild.getAudioManager(), never()).openAudioConnection(moved);
    assertEquals(1, service.getCurrentSong("1").id());
    assertEquals(List.of(song(2)), service.getQueueSnapshot("1").upcomingSongs());
    assertTrue(state.canRefill(song(1)));
  }

  @Test
  void movingBotTransfersControlsAndListeningTimeToNewChannel() throws Exception {
    when(voice.getMembers()).thenReturn(List.of(listener));
    completePausedRestore();
    service.setPaused("1", false);
    var moved = mock(VoiceChannel.class, org.mockito.Mockito.withSettings().extraInterfaces(AudioChannelUnion.class));
    var joined = (AudioChannelUnion) moved;
    when(moved.getId()).thenReturn("8");
    when(guild.getVoiceChannelById("8")).thenReturn(moved);
    when(guild.getSelfMember().hasPermission(moved, Permission.VOICE_CONNECT, Permission.VOICE_SPEAK))
        .thenReturn(true);
    var next = mock(Member.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
    when(next.getId()).thenReturn("9");
    when(moved.getMembers()).thenReturn(List.of(next));
    var event = botVoiceEvent(joined);
    var left = event.getChannelLeft();
    when(listener.getVoiceState().inAudioChannel()).thenReturn(true);
    when(listener.getVoiceState().getChannel()).thenReturn(left);
    when(next.getVoiceState().inAudioChannel()).thenReturn(true);
    when(next.getVoiceState().getChannel()).thenReturn(joined);
    when(guild.getAudioManager().getConnectedChannel()).thenReturn(joined);
    // AudioManager already reflects the move before the gateway callback arrives.
    assertNotNull(service.getVoiceAccessError(listener, guild, true));
    service.handleVoiceStateUpdate(event);
    assertEquals("8", service.getState("1").voiceChannelId());
    assertNotNull(service.getVoiceAccessError(listener, guild, true));
    assertNull(service.getVoiceAccessError(next, guild, true));
    Thread.sleep(1100);
    assertEquals(0, service.getCurrentSessionSeconds("1", "4"));
    assertTrue(service.getCurrentSessionSeconds("1", "9") >= 1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void disconnectOrMoveWithoutPermissionCancelsPendingRequestsAndLoads(boolean disconnected) throws Exception {
    when(database.getPlaybackSessions()).thenReturn(List.of(session("1", song(1), List.of())));
    service.restoreSessions();
    var callback = ArgumentCaptor.forClass(AudioLoadResultHandler.class);
    verify(manager).loadItemOrdered(any(), any(String.class), callback.capture());
    var destination = mock(AudioChannelUnion.class);
    when(destination.getId()).thenReturn("8");
    when(guild.getVoiceChannelById("8")).thenReturn(mock(VoiceChannel.class));
    try (var request = service.beginRequest("1", listener)) {
      service.handleVoiceStateUpdate(botVoiceEvent(disconnected ? null : destination));
      assertThrows(UserFacingException.class, () -> request.commit(() -> "late"));
      callback.getValue().trackLoaded(mock(AudioTrack.class));
      assertNull(service.getState("1"));
      verify(player, never()).startTrack(any(), anyBoolean());
      verify(guild.getAudioManager()).closeAudioConnection();
      verify(database).deletePlaybackSession("1");
    }
  }

  private GuildVoiceUpdateEvent botVoiceEvent(AudioChannelUnion joined) {
    var event = voiceEvent(false);
    var self = guild.getSelfMember();
    when(event.getMember()).thenReturn(self);
    when(event.getChannelJoined()).thenReturn(joined);
    return event;
  }

  @Test
  void stopDeletesSessionAfterAnInFlightSaveFinishes() throws Exception {
    when(database.getPlaybackSessions()).thenReturn(List.of(session("1", song(1), List.of())));
    CountDownLatch saving = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    List<String> completed = new CopyOnWriteArrayList<>();
    doAnswer(call -> {
      saving.countDown();
      if (release.await(5, TimeUnit.SECONDS)) {
        completed.add("save");
      }
      return null;
    }).when(database).savePlaybackSession(any());
    doAnswer(call -> {
      completed.add("delete");
      return null;
    }).when(database).deletePlaybackSession("1");
    service.restoreSessions();
    service.toggleTrackLoop("1");
    assertTrue(saving.await(5, TimeUnit.SECONDS));
    CompletableFuture<Void> stopped = CompletableFuture.runAsync(() -> service.stop("1"));
    try {
      verify(player, org.mockito.Mockito.timeout(3000)).stopTrack();
      assertTrue(completed.isEmpty());
    } finally {
      release.countDown();
    }
    stopped.get(5, TimeUnit.SECONDS);
    assertEquals(List.of("save", "delete"), completed);
  }

  @Test
  void recoversQueueOnlySessionAfterAnotherGuildFails() throws SQLException {
    when(jda.getGuildById("bad")).thenThrow(new IllegalArgumentException("Invalid guild ID"));
    when(database.getPlaybackSessions()).thenReturn(List.of(
        session("bad", song(3), List.of()),
        session("1", null, List.of(song(1), song(2)))
    ));
    service.restoreSessions();

    assertNull(service.getState("bad"));
    assertEquals("saved=2 loadsRequested=1 skipped=0 errors=1", service.restoreSummary());
    assertEquals(1, service.getState("1").pendingSong().id());
    assertEquals(List.of(song(2)), List.copyOf(service.getState("1").queue()));
  }

  @Test
  void skipsUnplayableSongBeforeConnecting() throws SQLException {
    Song invalid = new Song(1, "Broken", null, null, null, null, null, null, null, null, null);
    when(database.getPlaybackSessions()).thenReturn(List.of(session("1", invalid, List.of())));
    service.restoreSessions();
    assertNull(service.getState("1"));
    verify(manager, never()).createPlayer();
    assertEquals("saved=1 loadsRequested=0 skipped=1 errors=0", service.restoreSummary());
  }

  private static PlaybackSession session(String guildId, Song current, List<Song> queue) {
    return new PlaybackSession(guildId, "2", "3", null, current, queue, false, true, true, 80, "off");
  }

  private static Song song(int id) {
    return new Song(id, "Track", "Artist", null, null, null, null, "https://example.org/" + id, null, null, null);
  }
}
