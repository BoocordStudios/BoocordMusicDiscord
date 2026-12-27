package com.boocord.music.discord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.boocord.music.api.BoocordApiClient;
import com.boocord.music.audio.PlaybackService;
import com.boocord.music.config.BotConfig;
import com.boocord.music.db.DatabaseService;
import com.boocord.music.model.Song;
import com.boocord.music.model.UserLanguage;
import com.boocord.music.util.AppConstants;
import com.boocord.music.util.UserFacingException;
import java.sql.SQLException;
import java.util.List;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class InteractionListenerTest {
  private final PlaybackService playback = mock(PlaybackService.class);
  private final DatabaseService database = mock(DatabaseService.class);
  private final BoocordApiClient api = mock(BoocordApiClient.class);
  private final PaginationService pagination = mock(PaginationService.class);
  private final InteractionListener listener = new InteractionListener(api, database, playback, pagination);
  private final SlashCommandInteractionEvent command = mock(SlashCommandInteractionEvent.class, RETURNS_DEEP_STUBS);
  private final ButtonInteractionEvent button = mock(ButtonInteractionEvent.class, RETURNS_DEEP_STUBS);

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    when(command.getGuild().getId()).thenReturn("guild");
    when(command.getUser().getId()).thenReturn("user");
    when(button.getGuild().getId()).thenReturn("guild");
    when(button.getUser().getId()).thenReturn("user");
    var edit = mock(WebhookMessageEditAction.class, RETURNS_SELF);
    when(command.getHook().editOriginalComponents(anyList())).thenReturn(edit);
    when(button.getHook().editOriginalComponents(anyList())).thenReturn(edit);
  }

  @AfterEach
  void tearDown() {
    listener.shutdown();
  }

  @Test
  void onlyTheButtonTogglesPlayback() throws SQLException {
    when(command.getName()).thenReturn("pause");
    listener.handleSlashCommand(command);
    listener.handleSlashCommand(command);
    when(command.getName()).thenReturn("resume");
    listener.handleSlashCommand(command);
    listener.handleSlashCommand(command);
    verify(playback, times(2)).setPaused("guild", true);
    verify(playback, times(2)).setPaused("guild", false);
    verify(playback, never()).togglePause("guild");

    when(button.getComponentId()).thenReturn(AppConstants.ButtonIds.PAUSE_RESUME);
    listener.handleButton(button);
    verify(playback).togglePause("guild");
  }

  @Test
  void favoriteQueueDoesNotEnableCatalogRefills() throws SQLException {
    var request = mock(PlaybackService.PlaybackRequest.class);
    var requester = command.getMember();
    when(playback.beginRequest("guild", requester)).thenReturn(request);
    when(command.getName()).thenReturn("favoplay");
    List<Integer> ids = List.of(1, 2);
    List<Song> favorites = List.of(song(1, null), song(2, null));
    when(database.getFavorites("user")).thenReturn(ids);
    when(api.getSongsByIds(ids)).thenReturn(favorites);
    listener.handleSlashCommand(command);
    var guild = command.getGuild();
    var channel = command.getGuildChannel();
    verify(request).replaceQueue(
        eq(guild), eq(channel),
        argThat(queue -> queue.size() == favorites.size() && queue.containsAll(favorites)),
        eq(false), eq(UserLanguage.GERMAN)
    );
  }

  @Test
  void bothStopInteractionsCancelOnlyTheirPendingChannelBeforeFirstSession() throws SQLException {
    var service = new PlaybackService(mock(JDA.class), mock(BotConfig.class), api, database);
    var interactions = new InteractionListener(api, database, service, pagination);
    when(command.getName()).thenReturn("stop");
    when(button.getComponentId()).thenReturn(AppConstants.ButtonIds.STOP);
    when(command.getMember().getVoiceState().getChannel().getId()).thenReturn("A");
    when(button.getMember().getVoiceState().getChannel().getId()).thenReturn("B");
    try (var first = service.beginRequest("guild", command.getMember());
         var second = service.beginRequest("guild", button.getMember())) {
      interactions.handleSlashCommand(command);
      assertThrows(UserFacingException.class, () -> first.commit(() -> "cancelled"));
      assertEquals("ok", second.commit(() -> "ok"));
      interactions.handleButton(button);
      assertThrows(UserFacingException.class, () -> second.commit(() -> "cancelled"));
      try (var next = service.beginRequest("guild", command.getMember())) {
        assertEquals("ok", next.commit(() -> "ok"));
        when(command.getMember().getVoiceState().getChannel().getId()).thenReturn("B");
        assertThrows(UserFacingException.class, () -> next.commit(() -> "moved"));
      }
    } finally {
      interactions.shutdown();
      service.shutdown();
    }
  }

  @Test
  void lyricsLookupsOnlyReadPlaybackState() throws SQLException {
    when(command.getName()).thenReturn("lyrics");
    when(button.getComponentId()).thenReturn(AppConstants.ButtonIds.LYRICS);
    when(playback.getCurrentSong("guild")).thenReturn(song(1, null), song(2, null));
    when(api.getSongById(1)).thenReturn(song(1, "First"));
    when(api.getSongById(2)).thenReturn(song(2, "Second"));
    listener.handleSlashCommand(command);
    listener.handleButton(button);
    verify(playback, times(2)).getCurrentSong("guild");
    verifyNoMoreInteractions(playback);
    var commandHook = command.getHook();
    var buttonHook = button.getHook();
    verify(pagination).sendPaginatedReply(eq(commandHook), eq("user"), anyList(), eq(UserLanguage.GERMAN));
    verify(pagination).sendPaginatedReply(eq(buttonHook), eq("user"), anyList(), eq(UserLanguage.GERMAN));
  }

  private static Song song(int id, String lyrics) {
    return new Song(id, "Song " + id, "Artist", null, null, null, null, null, null, null, lyrics);
  }
}
