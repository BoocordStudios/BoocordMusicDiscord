package com.boocord.music.audio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

import com.boocord.music.api.BoocordApiClient;
import com.boocord.music.config.BotConfig;
import com.boocord.music.db.DatabaseService;
import com.boocord.music.discord.InteractionListener;
import com.boocord.music.discord.PaginationService;
import com.boocord.music.model.Song;
import com.boocord.music.model.UserLanguage;
import com.boocord.music.util.UserFacingException;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class QueueAcknowledgementTest {
  private final SlashCommandInteractionEvent command = mock(SlashCommandInteractionEvent.class, RETURNS_DEEP_STUBS);
  private final Guild guild = command.getGuild();
  private final Member member = command.getMember();
  private final GuildMessageChannel channel = command.getGuildChannel();
  private final AtomicReference<Consumer<Object>> ack = new AtomicReference<>();
  private final WebhookMessageEditAction<?> edit = mock(WebhookMessageEditAction.class, RETURNS_SELF);
  private final BoocordApiClient api = mock(BoocordApiClient.class);
  private final JDA jda = mock(JDA.class);
  private PlaybackService service;
  private InteractionListener listener;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() throws Exception {
    var voice = member.getVoiceState().getChannel();
    when(command.getUser().getId()).thenReturn("4");
    when(guild.getId()).thenReturn("1");
    when(guild.getAudioManager().getConnectedChannel()).thenReturn(null);
    when(voice.getId()).thenReturn("2");
    when(channel.getId()).thenReturn("3");
    when(member.getVoiceState().inAudioChannel()).thenReturn(true);
    when(guild.getSelfMember().hasPermission(voice, Permission.VOICE_CONNECT, Permission.VOICE_SPEAK))
        .thenReturn(true);
    var deferred = command.deferReply();
    doAnswer(call -> {
      ack.set(call.getArgument(0));
      return null;
    }).when(deferred).queue(any(), any());
    var hook = command.getHook();
    doReturn(edit).when(hook).editOriginalComponents(anyList());

    var database = mock(DatabaseService.class);
    when(database.getUserLanguage("4")).thenReturn(UserLanguage.GERMAN);
    when(database.getFavorites("4")).thenReturn(List.of(3));
    when(command.getOption("query").getAsString()).thenReturn("second");
    when(api.resolvePlayQuery("second")).thenReturn(song(2));
    when(api.getAllSongs()).thenReturn(List.of(song(3)));
    when(api.getSongsByIds(List.of(3))).thenReturn(List.of(song(3)));
    when(api.toSessionSong(any())).thenAnswer(call -> call.getArgument(0));
    service = new PlaybackService(jda, mock(BotConfig.class, RETURNS_DEEP_STUBS),
        api, database, mock(AudioPlayerManager.class, RETURNS_DEEP_STUBS));
    listener = new InteractionListener(api, database, service, mock(PaginationService.class));
  }

  @AfterEach
  void tearDown() {
    listener.shutdown();
    service.shutdown();
  }

  @ParameterizedTest
  @ValueSource(strings = {"shuffle", "favoplay"})
  void delayedAcknowledgementCannotOverwriteNewerConfirmedRequest(String name) {
    when(command.getName()).thenReturn(name);
    service.enqueueSong(guild, member, channel, song(1), false);
    listener.onSlashCommandInteraction(command);
    try (var newer = service.beginRequest("1", member)) {
      newer.queueSong(guild, channel, song(2), UserLanguage.GERMAN);
    }
    ack.get().accept(command.getHook());
    verify(edit, timeout(5000)).queue();
    if ("shuffle".equals(name)) {
      verify(api).getAllSongs();
    } else {
      verify(api).getSongsByIds(List.of(3));
    }
    assertEquals(List.of(song(2)), service.getQueueSnapshot("1").upcomingSongs());
  }

  @Test
  void delayedPlayAcknowledgementCannotRestartStoppedSession() {
    when(command.getName()).thenReturn("play");
    listener.onSlashCommandInteraction(command);
    service.stop(guild, member);
    ack.get().accept(command.getHook());
    verify(edit, timeout(5000)).queue();
    verify(api).resolvePlayQuery("second");
    assertNull(service.getState("1"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void delayedPlayAndRequestCannotModifyNewerReplacement(boolean shuffle) {
    service.enqueueSong(guild, member, channel, song(1), false);
    when(command.getName()).thenReturn("play");
    listener.onSlashCommandInteraction(command);
    try (var queued = service.beginRequest("1", member)) {
      try (var newer = service.beginRequest("1", member)) {
        newer.replaceQueue(guild, channel, List.of(song(3)), shuffle, UserLanguage.GERMAN);
      }
      assertThrows(UserFacingException.class, () -> queued.queueSong(guild, channel, song(2), UserLanguage.GERMAN));
    }
    ack.get().accept(command.getHook());
    verify(edit, timeout(5000)).queue();
    verify(api).resolvePlayQuery("second");
    assertEquals(List.of(song(3).withAutomatic(shuffle)), service.getQueueSnapshot("1").upcomingSongs());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void failedControlUpdateDoesNotUndoRequestOrder(boolean replacement) {
    service.enqueueSong(guild, member, channel, song(1), false);
    var state = service.getState("1");
    synchronized (state.lock()) {
      state.activate(mock(AudioTrack.class));
    }
    when(jda.getChannelById(GuildMessageChannel.class, "3")).thenThrow(new IllegalStateException("Discord"));
    try (var older = service.beginRequest("1", member)) {
      try (var newer = service.beginRequest("1", member)) {
        assertThrows(IllegalStateException.class, () -> {
          if (replacement) {
            newer.replaceQueue(guild, channel, List.of(song(2)), false, UserLanguage.GERMAN);
          } else {
            newer.queueSong(guild, channel, song(2), UserLanguage.GERMAN);
          }
        });
      }
      assertThrows(UserFacingException.class,
          () -> older.replaceQueue(guild, channel, List.of(song(3)), true, UserLanguage.GERMAN));
      if (replacement) {
        assertThrows(UserFacingException.class, () -> older.play(guild, channel, song(3), UserLanguage.GERMAN));
      }
    }
    assertEquals(List.of(song(2)), service.getQueueSnapshot("1").upcomingSongs());
  }

  private static Song song(int id) {
    return new Song(id, "Track", "Artist", null, null, null, null, "https://example.org/" + id, null, null, null);
  }
}
