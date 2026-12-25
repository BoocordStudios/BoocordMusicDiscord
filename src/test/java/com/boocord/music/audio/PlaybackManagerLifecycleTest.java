package com.boocord.music.audio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.boocord.music.api.BoocordApiClient;
import com.boocord.music.config.BotConfig;
import com.boocord.music.db.DatabaseService;
import com.boocord.music.model.PlaybackSession;
import com.boocord.music.model.Song;
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.player.event.AudioEventListener;
import com.sedmelluq.discord.lavaplayer.player.event.TrackEndEvent;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackEndReason;
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.source.http.HttpAudioSourceManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PlaybackManagerLifecycleTest {
  private final JDA jda = mock(JDA.class);
  private final DatabaseService database = mock(DatabaseService.class);
  private final BoocordApiClient api = mock(BoocordApiClient.class);
  private final BotConfig config = new BotConfig(null, null, null, new BotConfig.PlayerConfig(60000, 100));

  @Test
  void idleStartupAndShutdownNeverConstructLavaplayer() {
    try (var managers = mockConstruction(DefaultAudioPlayerManager.class)) {
      var service = new PlaybackService(jda, config, api, database);
      service.restoreSessions();
      service.shutdown();
      assertTrue(managers.constructed().isEmpty());
    }
  }

  @Test
  void restoredGuildsShareOneManagerWhichIsClosedOnce() throws SQLException {
    var sessions = List.of(session("1"), session("2"));
    when(database.getPlaybackSessions()).thenReturn(sessions);
    when(api.toSessionSong(any())).thenCallRealMethod();
    try (var sources = mockConstruction(HttpAudioSourceManager.class);
         var managers = mockConstruction(DefaultAudioPlayerManager.class, (manager, context) ->
             when(manager.createPlayer()).thenAnswer(invocation -> mock(AudioPlayer.class)))) {
      var service = new PlaybackService(jda, config, api, database);
      try {
        assertTrue(managers.constructed().isEmpty());
        service.restoreSessions();
        assertEquals(1, managers.constructed().size());
        assertEquals(1, sources.constructed().size());
        var manager = managers.constructed().get(0);
        verify(manager).registerSourceManager(sources.constructed().get(0));
        verify(manager, times(2)).createPlayer();
      } finally {
        service.shutdown();
      }
      service.shutdown();
      verify(managers.constructed().get(0)).shutdown();
    }
  }

  @Test
  void trackEndingWhileAnotherGuildShutsDownPreservesNextSong() throws Exception {
    var manager = mock(AudioPlayerManager.class);
    when(manager.createPlayer()).thenAnswer(call -> mock(AudioPlayer.class));
    when(api.toSessionSong(any())).thenCallRealMethod();
    var next = new Song(3, "Next", "Artist", null, null, null, null, "https://example.org/3", null, null, null);
    var sessions = List.of(session("1", List.of(next)), session("2", List.of(next)));
    when(database.getPlaybackSessions()).thenReturn(sessions);
    var service = new PlaybackService(jda, config, api, database, manager);
    var saved = new ArrayList<PlaybackSession>();
    try {
      service.restoreSessions();
      var callbacks = ArgumentCaptor.forClass(AudioLoadResultHandler.class);
      verify(manager, times(2)).loadItemOrdered(any(), anyString(), callbacks.capture());
      for (int i = 0; i < 2; i++) {
        var track = mock(AudioTrack.class);
        when(track.getPosition()).thenReturn(5000L);
        callbacks.getAllValues().get(i).trackLoaded(track);
        drain(service.getState(Integer.toString(i + 1)));
      }
      doAnswer(call -> {
        PlaybackSession snapshot = call.getArgument(0);
        if (!service.getState(snapshot.guildId()).retired()) {
          return null;
        }
        saved.add(snapshot);
        if (saved.size() == 1) {
          var other = service.getState(snapshot.guildId().equals("1") ? "2" : "1");
          var listener = ArgumentCaptor.forClass(AudioEventListener.class);
          verify(other.audioPlayer()).addListener(listener.capture());
          listener.getValue().onEvent(new TrackEndEvent(
              other.audioPlayer(), other.currentTrack(), AudioTrackEndReason.FINISHED));
          drain(other);
        }
        return null;
      }).when(database).savePlaybackSession(any());
      service.shutdown();
      assertEquals(2, saved.size());
      assertEquals(3, saved.get(1).currentSong().id());
      verify(manager, times(2)).loadItemOrdered(any(), anyString(), any());
    } finally {
      service.shutdown();
    }
  }

  private static void drain(GuildPlaybackState state) throws Exception {
    var done = new CompletableFuture<Void>();
    state.dispatch(Runnable::run, () -> done.complete(null));
    done.get(3, TimeUnit.SECONDS);
  }

  private PlaybackSession session(String id) {
    return session(id, List.of());
  }

  private PlaybackSession session(String id, List<Song> queue) {
    Guild guild = mock(Guild.class, RETURNS_DEEP_STUBS);
    VoiceChannel voice = mock(VoiceChannel.class);
    GuildMessageChannel text = mock(GuildMessageChannel.class);
    when(jda.getGuildById(id)).thenReturn(guild);
    when(guild.getId()).thenReturn(id);
    when(guild.getAudioManager().getConnectedChannel()).thenReturn(null);
    when(guild.getVoiceChannelById("v" + id)).thenReturn(voice);
    when(voice.getId()).thenReturn("v" + id);
    when(guild.getSelfMember().hasPermission(voice, Permission.VOICE_CONNECT, Permission.VOICE_SPEAK))
        .thenReturn(true);
    when(jda.getChannelById(GuildMessageChannel.class, "t" + id)).thenReturn(text);
    when(text.getId()).thenReturn("t" + id);
    Song song = new Song(1, "Song", "Artist", null, null, null, null, "https://example.org/1", null, null, null);
    return new PlaybackSession(id, "v" + id, "t" + id, null, song, queue, false, true, true, 80, "off");
  }
}
