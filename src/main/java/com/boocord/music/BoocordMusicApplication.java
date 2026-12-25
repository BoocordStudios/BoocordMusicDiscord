package com.boocord.music;

import com.boocord.music.api.BoocordApiClient;
import com.boocord.music.audio.PlaybackService;
import com.boocord.music.config.BotConfig;
import com.boocord.music.config.ConfigLoader;
import com.boocord.music.db.DatabaseService;
import com.boocord.music.discord.CommandRegistrar;
import com.boocord.music.discord.InteractionListener;
import com.boocord.music.discord.PaginationService;
import java.util.logging.Level;
import java.util.logging.Logger;
import moe.kyokobot.libdave.NativeDaveFactory;
import moe.kyokobot.libdave.jda.LDJDADaveSessionFactory;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.OnlineStatus;
import net.dv8tion.jda.api.audio.AudioModuleConfig;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.messages.MessageRequest;

public final class BoocordMusicApplication {
  private static final Logger LOGGER = Logger.getLogger(BoocordMusicApplication.class.getName());

  private BoocordMusicApplication() {
  }

  static JDABuilder gatewayBuilder(String token) {
    // JDA always requests GUILDS. Slash commands and buttons arrive independently of message intents.
    return JDABuilder.createLight(token, GatewayIntent.GUILD_VOICE_STATES)
        .enableCache(CacheFlag.VOICE_STATE)
        .setMemberCachePolicy(MemberCachePolicy.VOICE);
  }

  public static void main(String[] args) throws Exception {
    ConfigLoader loader = new ConfigLoader();
    BotConfig config = loader.load();
    int diagnosticsSeconds = loader.diagnosticsSeconds();
    DatabaseService databaseService = new DatabaseService(config.database());
    databaseService.initialize();
    MessageRequest.setDefaultMentions(java.util.Set.of());

    JDA jda = gatewayBuilder(config.discordToken())
        .setStatus(OnlineStatus.ONLINE)
        .setActivity(Activity.playing("music.boocord.com"))
        .setAudioModuleConfig(new AudioModuleConfig()
            .withDaveSessionFactory(new LDJDADaveSessionFactory(new NativeDaveFactory())))
        .build()
        .awaitReady();

    BoocordApiClient apiClient = new BoocordApiClient(config.api());
    PaginationService paginationService = new PaginationService(databaseService);
    PlaybackService playbackService = new PlaybackService(jda, config, apiClient, databaseService);
    InteractionListener interactionListener = new InteractionListener(
        apiClient,
        databaseService,
        playbackService,
        paginationService
    );

    var diagnostics = new ConsoleDiagnostics(jda, playbackService, System.out);
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      diagnostics.close();
      try {
        interactionListener.shutdown();
        playbackService.shutdown();
      } catch (Exception | LinkageError exception) {
        LOGGER.log(Level.WARNING, "Failed to shut down playback.", exception);
      }

      try {
        databaseService.close();
      } catch (Exception exception) {
        LOGGER.log(Level.WARNING, "Failed to close the database connection pool.", exception);
      }

      try {
        jda.shutdownNow();
      } catch (Exception exception) {
        LOGGER.log(Level.WARNING, "Failed to shut down the Discord client.", exception);
      }
    }));

    playbackService.restoreSessions();
    jda.addEventListener(interactionListener);
    CommandRegistrar.register(jda);
    diagnostics.start(System.in, diagnosticsSeconds);
  }
}
